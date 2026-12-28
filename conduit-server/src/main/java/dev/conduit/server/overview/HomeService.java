package dev.conduit.server.overview;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.alarm.AlarmDtos.AlarmView;
import dev.conduit.server.alarm.AlarmService;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.device.Device;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.overview.HomeDtos.ActivityView;
import dev.conduit.server.overview.HomeDtos.AlarmSummary;
import dev.conduit.server.overview.HomeDtos.AttentionDevice;
import dev.conduit.server.overview.HomeDtos.Point;
import dev.conduit.server.overview.HomeDtos.Reason;
import dev.conduit.server.overview.HomeDtos.SiteStatus;
import dev.conduit.server.overview.HomeDtos.StatusView;
import dev.conduit.server.overview.HomeDtos.Uplink;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 首页：告警概况、需要关注的设备、站点状态、上报与告警趋势。全部按调用者的可见范围统计，与告警中心、设备列表的条数一致。
 * 没有权限的块返回 null，由界面隐藏。
 */
@Service
public class HomeService {

    static final int LIST_LIMIT = 5;
    static final int SITE_LIMIT = 6;
    /** 离线设备最多先占几个位置：一次断网不能把其他问题全挤掉。 */
    static final int OFFLINE_FIRST = 3;
    /** 今天告警达到几次算频繁。 */
    static final int FREQUENT = 3;
    /** 首页的「今天」固定按北京时间，与小时汇总、报表缺省时区一致。 */
    private static final long ZONE_HOURS = 8;
    private static final long HOUR = UplinkStats.HOUR;
    private static final long DAY = 24 * HOUR;
    private static final Logger log = LoggerFactory.getLogger(HomeService.class);

    private final TenantDevices devices;
    private final ProductMapper products;
    private final SiteMapper sites;
    private final AlarmService alarms;
    private final UplinkStats uplink;
    private final Clock clock;

    public HomeService(TenantDevices devices, ProductMapper products, SiteMapper sites, AlarmService alarms,
                       UplinkStats uplink, Clock clock) {
        this.devices = devices;
        this.products = products;
        this.sites = sites;
        this.alarms = alarms;
        this.uplink = uplink;
        this.clock = clock;
    }

    /** 现在的状态：告警、需要关注的设备、站点。 */
    public StatusView status(AuthPrincipal actor) {
        TenantDevices.View view = devices.visible();
        List<Device> enabled = view.devices().stream().filter(d -> Device.ENABLED.equals(d.getStatus())).toList();
        boolean canReadAlarms = holds(AlarmService.READ);
        return new StatusView(canReadAlarms ? alarmSummary(actor) : null,
                view.states() == null ? null : attention(enabled, view, canReadAlarms),
                holds("site.read") ? siteStatus(enabled, view, canReadAlarms) : null);
    }

    /** 趋势：近 24 小时上报条数、近 7 天新增告警。 */
    public ActivityView activity() {
        return new ActivityView(holdsForTenant("device.read") ? uplink() : null,
                holds(AlarmService.READ) ? alarmTrend() : null);
    }

    private AlarmSummary alarmSummary(AuthPrincipal actor) {
        Map<String, Long> bySeverity = alarms.activeBySeverity();
        List<AlarmView> top = new ArrayList<>();
        for (String severity : List.of("CRITICAL", "MAJOR", "MINOR")) {
            if (top.size() < LIST_LIMIT) {
                top.addAll(alarms.list(actor, "OPEN_OR_UNACKED", severity, null, null, null, null, null, null, null, 1,
                        LIST_LIMIT - top.size()).items());
            }
        }
        long mine = alarms.count(alarms.prepare(actor, "OPEN_OR_UNACKED", (String) null, null, null, null, null, null, null, "me"));
        return new AlarmSummary(bySeverity.getOrDefault("CRITICAL", 0L), bySeverity.getOrDefault("MAJOR", 0L),
                bySeverity.getOrDefault("MINOR", 0L), mine, top);
    }

    private List<AttentionDevice> attention(List<Device> enabled, TenantDevices.View view, boolean canReadAlarms) {
        List<Device> notOnline = enabled.stream().filter(d -> !view.online(d)).toList();
        Map<Long, String> names = products.selectList(new LambdaQueryWrapper<Product>().select(Product::getId, Product::getName))
                .stream().collect(Collectors.toMap(Product::getId, Product::getName));
        List<AttentionDevice> offline = new ArrayList<>();
        List<AttentionDevice> never = new ArrayList<>();
        for (Device d : notOnline) {
            Presence p = view.states().get(d.getDeviceKey());
            Long last = view.reportedAt().get(d.getDeviceKey());
            if (p == null && last == null) {
                never.add(item(d, names, Reason.NEVER_REPORTED, null, null));
            } else {
                offline.add(item(d, names, Reason.OFFLINE, p != null ? Long.valueOf(p.since()) : last, null));
            }
        }
        offline.sort(Comparator.comparing(AttentionDevice::since));
        never.sort(Comparator.comparing(AttentionDevice::name));

        List<AttentionDevice> frequent = new ArrayList<>();
        if (canReadAlarms) {
            Map<Long, Long> today = alarms.openedByDevice(dayStart(today()));
            enabled.stream().filter(d -> today.getOrDefault(d.getId(), 0L) >= FREQUENT)
                    .forEach(d -> frequent.add(item(d, names, Reason.FREQUENT_ALARMS, null, today.get(d.getId()))));
            frequent.sort(Comparator.comparing(AttentionDevice::count).reversed());
        }
        return pick(offline, never, frequent);
    }

    /** 离线的先取前几台，再依次取从未上报、告警频繁的，不足时由其余离线的补满；一台设备只出现一次。 */
    static List<AttentionDevice> pick(List<AttentionDevice> offline, List<AttentionDevice> never, List<AttentionDevice> frequent) {
        int first = Math.min(OFFLINE_FIRST, offline.size());
        List<AttentionDevice> ordered = new ArrayList<>(offline.subList(0, first));
        ordered.addAll(never);
        ordered.addAll(frequent);
        ordered.addAll(offline.subList(first, offline.size()));
        Set<String> seen = new HashSet<>();
        return ordered.stream().filter(d -> seen.add(d.deviceKey())).limit(LIST_LIMIT).toList();
    }

    private static AttentionDevice item(Device d, Map<Long, String> names, Reason reason, Long since, Long count) {
        return new AttentionDevice(d.getDeviceKey(), d.getName(), names.get(d.getProductId()), reason, since, count);
    }

    /** 有问题的站点在前：活跃告警多的、离线多的、设备多的。没有启用设备的站点不列。 */
    private List<SiteStatus> siteStatus(List<Device> enabled, TenantDevices.View view, boolean canReadAlarms) {
        Map<Long, Long> alarmsByDevice = canReadAlarms ? alarms.activeByDevice() : Map.of();
        Map<Long, List<Device>> bySite = enabled.stream().collect(Collectors.groupingBy(Device::getSiteId));
        List<Site> visible = ScopeAccess.withPermission("site.read", () -> sites.selectList(
                new LambdaQueryWrapper<Site>().select(Site::getId, Site::getCode, Site::getName)));
        return visible.stream().filter(s -> bySite.containsKey(s.getId())).map(s -> {
            List<Device> in = bySite.get(s.getId());
            Integer online = view.states() == null ? null : (int) in.stream().filter(view::online).count();
            Long active = canReadAlarms ? in.stream().mapToLong(d -> alarmsByDevice.getOrDefault(d.getId(), 0L)).sum() : null;
            return new SiteStatus(s.getCode(), s.getName(), in.size(), online, active);
        }).sorted(Comparator.comparing((SiteStatus s) -> s.activeAlarms() == null ? 0 : -s.activeAlarms())
                .thenComparing(s -> s.onlineCount() == null ? 0 : s.onlineCount() - s.deviceCount())
                .thenComparing(s -> -s.deviceCount()).thenComparing(SiteStatus::name)).limit(SITE_LIMIT).toList();
    }

    /** 上报条数；Redis 不可用时为 null。 */
    private Uplink uplink() {
        try {
            return uplink.view(List.of(TenantContext.require()), dayStart(today()) / HOUR);
        } catch (DataAccessException e) {
            log.warn("Uplink statistics unavailable: {}", e.toString());
            return null;
        }
    }

    private List<Point> alarmTrend() {
        long today = today();
        Map<Long, Long> byDay = new HashMap<>(alarms.openedByDay(dayStart(today - 6), ZONE_HOURS * 3600));
        List<Point> result = new ArrayList<>();
        for (long d = today - 6; d <= today; d++) {
            result.add(new Point(dayStart(d), byDay.getOrDefault(d, 0L)));
        }
        return result;
    }

    private long today() {
        return Math.floorDiv(clock.millis() + ZONE_HOURS * HOUR, DAY);
    }

    /** 给定时刻所在那天（北京时间）的 0 点，毫秒。 */
    public static long todayStart(long millis) {
        return dayStart(Math.floorDiv(millis + ZONE_HOURS * HOUR, DAY));
    }

    static long dayStart(long day) {
        return day * DAY - ZONE_HOURS * HOUR;
    }

    /** 在任何范围持有该权限；未启用强制授权时不限制。 */
    private static boolean holds(String permission) {
        AuthorizationContext.State state = AuthorizationContext.current();
        return state == null || state.scope().tenantPermission(permission)
                || !ScopeAccess.grants(state.scope(), permission).empty();
    }

    private static boolean holdsForTenant(String permission) {
        AuthorizationContext.State state = AuthorizationContext.current();
        return state == null || state.scope().tenantPermission(permission);
    }
}
