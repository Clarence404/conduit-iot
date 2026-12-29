package dev.conduit.server.platform;

import dev.conduit.server.metrics.ThroughputSampler;
import dev.conduit.server.metrics.ThroughputSampler.ThroughputView;
import dev.conduit.server.overview.DeadLetterReader;
import dev.conduit.server.overview.HomeDtos.Uplink;
import dev.conduit.server.overview.HomeService;
import dev.conduit.server.overview.Snapshots;
import dev.conduit.server.overview.UplinkStats;
import dev.conduit.server.platform.PlatformDtos.AttentionReason;
import dev.conduit.server.platform.PlatformDtos.Health;
import dev.conduit.server.platform.PlatformDtos.PlatformStatus;
import dev.conduit.server.platform.PlatformDtos.TenantAttention;
import dev.conduit.server.platform.PlatformDtos.TenantStatus;
import dev.conduit.server.platform.PlatformDtos.Totals;
import dev.conduit.server.platform.TenantStats.TenantCounts;
import dev.conduit.server.rollup.RollupScheduler;
import dev.conduit.server.rules.runtime.RulesRuntimeDtos.StreamView;
import dev.conduit.server.rules.runtime.RulesRuntimeService;
import dev.conduit.server.tenant.Tenant;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.tenant.system.PlatformStatsMapper;
import dev.conduit.server.tenant.system.PlatformStatsMapper.TenantAlarms;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 平台首页：系统状态、需要关注的租户、各租户概况与全平台上报量。跨租户只读统计，取自共用快照（{@link Snapshots}），
 * 不在每次打开页面时逐台读取设备。只给出条数，不含任何租户的业务内容。
 */
@Service
public class PlatformHomeService {

    private static final String KEY = "platform-status";
    static final int LIST_LIMIT = 5;
    static final int TENANT_LIMIT = 8;
    /** 离线设备达到这个比例才算需要关注：少量离线是常态。 */
    static final double OFFLINE_SHARE = 0.2;
    private static final Logger log = LoggerFactory.getLogger(PlatformHomeService.class);

    private final Snapshots snapshots;
    private final TenantMapper tenants;
    private final TenantStats stats;
    private final PlatformStatsMapper mapper;
    private final UplinkStats uplink;
    private final DeadLetterReader deadLetters;
    private final RulesRuntimeService rules;
    private final RollupScheduler rollup;
    private final ThroughputSampler throughput;
    private final Clock clock;

    public PlatformHomeService(Snapshots snapshots, TenantMapper tenants, TenantStats stats, PlatformStatsMapper mapper,
                               UplinkStats uplink, DeadLetterReader deadLetters, RulesRuntimeService rules,
                               RollupScheduler rollup, ThroughputSampler throughput, Clock clock) {
        this.snapshots = snapshots;
        this.tenants = tenants;
        this.stats = stats;
        this.mapper = mapper;
        this.uplink = uplink;
        this.deadLetters = deadLetters;
        this.rules = rules;
        this.rollup = rollup;
        this.throughput = throughput;
        this.clock = clock;
    }

    /** 平台首页的状态，最多约一分钟前的数据。 */
    public PlatformStatus status() {
        return snapshots.get(KEY, this::load);
    }

    /** 提前在后台读取。 */
    public void warm() {
        snapshots.warm(KEY, this::load);
    }

    private PlatformStatus load() {
        List<Tenant> all = tenants.selectList(null);
        TenantStats.Snapshot counts = stats.snapshot();
        Map<Long, TenantAlarms> alarms = new HashMap<>();
        long[] push = new long[1];
        TenantContext.callAsSystem("platform-home", () -> {
            mapper.activeAlarms().forEach(a -> alarms.put(a.tenantId(), a));
            push[0] = mapper.failingPushes();
            return null;
        });
        long dayStartHour = HomeService.todayStart(clock.millis()) / UplinkStats.HOUR;
        List<TenantStatus> rows = new ArrayList<>();
        for (Tenant t : all) {
            TenantCounts c = counts.of(t.getId());
            TenantAlarms a = alarms.getOrDefault(t.getId(), new TenantAlarms(t.getId(), 0, 0));
            Uplink u = safe("uplink", () -> uplink.view(List.of(t.getId()), dayStartHour));
            rows.add(new TenantStatus(t.getCode(), t.getName(), Tenant.ACTIVE.equals(t.getStatus()), c.deviceCount(),
                    c.enabledCount(), c.onlineCount(), u == null ? null : u.today(), a.active(), a.critical()));
        }
        rows.sort(Comparator.comparingInt(TenantStatus::deviceCount).reversed().thenComparing(TenantStatus::code));
        Integer dead = safe("dead letters", () -> deadLetters.since(clock.millis() - UplinkStats.HOUR, 10_000).size());
        ThroughputView t = throughput.snapshot();
        Totals totals = new Totals(all.size(), (int) rows.stream().filter(TenantStatus::active).count(), counts.deviceCount(),
                rows.stream().mapToInt(TenantStatus::enabledCount).sum(), counts.onlineCount(), t.ingestTps(), t.peakTps());
        return new PlatformStatus(totals, health(push[0]), attention(rows), rows.stream().limit(TENANT_LIMIT).toList(),
                safe("uplink", () -> uplink.view(all.stream().map(Tenant::getId).toList(), dayStartHour)), dead);
    }

    private Health health(long failingPushes) {
        List<StreamView> streams = safe("rules runtime", () -> rules.status().streams());
        Integer running = streams == null ? null : (int) streams.stream().filter(s -> s.owner() != null).count();
        Long lag = streams == null ? null : streams.stream().map(StreamView::lagMs).filter(Objects::nonNull).max(Long::compare).orElse(null);
        return new Health(streams == null ? null : streams.size(), running, lag, rollup.pendingDays(), failingPushes);
    }

    /** 先列有紧急告警的，再列大量设备离线的，最后是还没有设备的；停用的租户不列，一个租户只出现一次。 */
    static List<TenantAttention> attention(List<TenantStatus> rows) {
        List<TenantAttention> result = new ArrayList<>();
        rows.stream().filter(r -> r.active() && r.criticalAlarms() > 0)
                .sorted(Comparator.comparingLong(TenantStatus::criticalAlarms).reversed())
                .forEach(r -> result.add(new TenantAttention(r.code(), r.name(), AttentionReason.CRITICAL_ALARMS, r.criticalAlarms())));
        Function<TenantStatus, Integer> offline = r -> r.onlineCount() == null ? 0 : Math.max(0, r.enabledCount() - r.onlineCount());
        rows.stream().filter(r -> r.active() && r.enabledCount() > 0 && offline.apply(r) >= Math.max(1, r.enabledCount() * OFFLINE_SHARE))
                .sorted(Comparator.comparing(offline).reversed())
                .forEach(r -> result.add(new TenantAttention(r.code(), r.name(), AttentionReason.DEVICES_OFFLINE, offline.apply(r))));
        rows.stream().filter(r -> r.active() && r.deviceCount() == 0)
                .forEach(r -> result.add(new TenantAttention(r.code(), r.name(), AttentionReason.NO_DEVICES, 0)));
        return new ArrayList<>(result.stream().collect(Collectors.toMap(TenantAttention::code, a -> a, (a, b) -> a,
                java.util.LinkedHashMap::new)).values()).stream().limit(LIST_LIMIT).toList();
    }

    /** 一项读不到时为 null，不影响其他项。 */
    private static <T> T safe(String what, java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (DataAccessException e) {
            log.warn("Platform home: {} unavailable: {}", what, e.toString());
            return null;
        }
    }
}
