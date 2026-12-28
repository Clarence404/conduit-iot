package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import dev.conduit.server.alarm.AlarmDtos.AckRequest;
import dev.conduit.server.alarm.AlarmDtos.AckResult;
import dev.conduit.server.alarm.AlarmDtos.AlarmDetail;
import dev.conduit.server.alarm.AlarmDtos.AlarmView;
import dev.conduit.server.alarm.AlarmDtos.EventView;
import dev.conduit.server.alarm.AlarmDtos.NotificationView;
import dev.conduit.server.alarm.AlarmDtos.UserRef;
import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AppUserMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.batch.BatchAccess;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.organization.OrganizationScope;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 告警查询与确认（V0.5-B spec 4、7、8）。告警按设备范围授权：列表在 SQL 中按调用者 {@code alarm.read} 的设备范围过滤
 * （与规则列表的活跃告警数同一谓词），详情与确认先查设备范围，范围外 404 / 跳过，不泄露存在性。shadow 授权模式下
 * 只按租户过滤，写权限由旧路径矩阵（租户管理员可确认、只读不可）在 SecurityConfig 判定。
 *
 * <p><b>状态</b>：ACTIVE（库中 ACTIVE，确认与否都算）、UNACKED（已恢复未确认）、CLOSED（{@code closed_at} 非空，已恢复且已确认）。
 * 默认列表 {@code OPEN_OR_UNACKED} = 尚未关闭（{@code closed_at} 为空）。
 *
 * <p><b>确认</b>：活跃告警可先确认（记确认，恢复时由 {@code AlarmWriter} 一并关闭）；已恢复的确认即关闭并写 CLOSED 事件。
 * 条件 UPDATE 只改未确认的行，重复确认不改字段、不重复记事件。一次请求一行 INFO（条数、操作人）。
 */
@Service
public class AlarmService {

    private static final Logger log = LoggerFactory.getLogger(AlarmService.class);

    /** 查看告警。 */
    public static final String READ = "alarm.read";
    /** 确认告警。 */
    public static final String ACK = "alarm.ack";
    /** 一次确认的告警个数上限。 */
    static final int MAX_ACK_IDS = 100;
    static final int MAX_NOTE = 256;

    /** 列表的状态筛选。 */
    public enum StateFilter { OPEN_OR_UNACKED, ACTIVE, UNACKED, CLOSED, ALL }

    private final AlarmMapper alarms;
    private final AlarmEventMapper events;
    private final AlarmNotificationMapper notifications;
    private final DeviceMapper devices;
    private final AppUserMapper users;
    private final SiteMapper sites;
    private final ProductMapper products;
    private final AlarmChannelStatus channel;
    private final TransactionTemplate tx;
    private final Clock clock;

    public AlarmService(AlarmMapper alarms, AlarmEventMapper events, AlarmNotificationMapper notifications,
                        DeviceMapper devices, AppUserMapper users, SiteMapper sites, ProductMapper products,
                        AlarmChannelStatus channel, TransactionTemplate tx, Clock clock) {
        this.alarms = alarms;
        this.events = events;
        this.notifications = notifications;
        this.devices = devices;
        this.users = users;
        this.sites = sites;
        this.products = products;
        this.channel = channel;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * 分页列出调用者可见的告警，按开启时刻倒序。
     *
     * @param actor     调用者（shadow 授权模式下按角色计算行级 canAck）
     * @param state     状态筛选，缺省 {@code OPEN_OR_UNACKED}；非法值 400
     * @param severity  可选，CRITICAL / MAJOR / MINOR；非法值 400
     * @param type      可选，规则类型 THRESHOLD / OFFLINE / DAILY；非法值 400
     * @param productKey 可选；产品不存在返回空页
     * @param deviceKey  可选；设备不存在或不在调用者范围内返回空页
     * @param from      可选，开启时刻下限（毫秒，含）
     * @param to        可选，开启时刻上限（毫秒，不含）
     * @param scope     可选（V0.6-A），由 {@code OrganizationScopeResolver} 按 alarm.read 解析的项目 / 站点 / 资产范围；
     *                  按告警设备的<b>当前</b>归属过滤，与调用者的设备范围子查询并列；null 不按组织筛选
     * @param assignee  可选（V0.6-B）：{@code me} = 指派给调用者、{@code none} = 未指派、其他按本租户用户名；用户名不存在返回空页
     */
    public PageView<AlarmView> list(AuthPrincipal actor, String state, String severity, String type, String productKey, String deviceKey,
                                    Long from, Long to, OrganizationScope scope, String assignee, int page, int size) {
        AlarmQuery query = prepare(actor, state, severity, type, productKey, deviceKey, from, to, scope, assignee);
        if (query.empty()) {
            return new PageView<>(List.of(), 0, page, size);
        }
        LambdaQueryWrapper<AlarmEntity> q = wrapper(query);
        ordered(q);
        Page<AlarmEntity> result = BatchAccess.withPermission(READ, () -> alarms.selectPage(new Page<>(page, size), q));
        return new PageView<>(views(result.getRecords(), actor.role()), result.getTotal(), page, size);
    }

    /**
     * 解析后的告警筛选（V0.6-B 导出复用）：状态、级别、类型已校验，产品、设备、指派用户名已查成 id，只查一次；
     * 之后每次 {@link #wrapper} 构造查询条件都不再访问数据库。
     *
     * @param severities 级别集合（V0.6-C 由单个级别扩展，报表按集合筛选），空集合 = 全部级别；不可变
     * @param empty 产品、设备或指派用户名不存在：结果必为空
     */
    public record AlarmQuery(StateFilter state, Set<Severity> severities, RuleType type, Long from, Long to, Long productId,
                             Long deviceId, boolean unassigned, Long assigneeUserId, OrganizationScope scope,
                             boolean empty) {
    }

    /**
     * 导出用的游标（V0.6-B spec 4.3）：上一页最后一条的开启时刻与 id。按列表顺序（开启时刻倒序、id 倒序）取下一页时
     * 用 {@code opened_at < t or (opened_at = t and id < id)}，翻页期间被确认、关闭或新开的告警不会让后面的行被跳过。
     */
    public record Cursor(OffsetDateTime openedAt, long id) {
    }

    /**
     * 校验并解析筛选参数（含义同 {@link #list}）。产品、设备、指派用户名不存在时返回 {@code empty = true}。
     *
     * @throws ApiException 400：状态、级别、类型取值非法
     */
    public AlarmQuery prepare(AuthPrincipal actor, String state, String severity, String type, String productKey,
                              String deviceKey, Long from, Long to, OrganizationScope scope, String assignee) {
        Severity severityFilter = parse(Severity.class, severity,
                v -> ApiException.badRequest("INVALID_REQUEST", "alarmSeverityFilter", v));
        return prepare(actor, state, severityFilter == null ? Set.of() : Set.of(severityFilter), type, productKey,
                deviceKey, from, to, scope, assignee);
    }

    /**
     * 同 {@link #prepare(AuthPrincipal, String, String, String, String, String, Long, Long, OrganizationScope, String)}，
     * 级别为集合（V0.6-C 报表的 {@code severities} 参数）。
     *
     * @param severities 级别集合，null 或空集合 = 全部级别
     * @throws ApiException 400：状态、类型取值非法
     */
    public AlarmQuery prepare(AuthPrincipal actor, String state, Set<Severity> severities, String type,
                              String productKey, String deviceKey, Long from, Long to, OrganizationScope scope,
                              String assignee) {
        StateFilter stateFilter = parse(StateFilter.class, state,
                v -> ApiException.badRequest("INVALID_REQUEST", "alarmStateFilter", v));
        Set<Severity> severityFilter = severities == null || severities.isEmpty() ? Set.of()
                : Set.copyOf(severities);
        RuleType typeFilter = parse(RuleType.class, type,
                v -> ApiException.badRequest("INVALID_REQUEST", "ruleTypeFilter", v));
        StateFilter st = stateFilter == null ? StateFilter.OPEN_OR_UNACKED : stateFilter;
        Long productId = null;
        Long deviceId = null;
        boolean unassigned = false;
        Long assigneeUserId = null;
        boolean empty = false;
        if (productKey != null && !productKey.isBlank()) {
            Product p = products.selectOne(new LambdaQueryWrapper<Product>().eq(Product::getProductKey, productKey));
            empty = p == null;
            productId = p == null ? null : p.getId();
        }
        if (!empty && deviceKey != null && !deviceKey.isBlank()) {
            Device d = devices.selectOne(new LambdaQueryWrapper<Device>().eq(Device::getDeviceKey, deviceKey));
            empty = d == null;
            deviceId = d == null ? null : d.getId();
        }
        if (!empty && assignee != null && !assignee.isBlank()) {
            switch (assignee) {
                case "me" -> assigneeUserId = actor.userId();
                case "none" -> unassigned = true;
                default -> {
                    // app_user 不受租户拦截器过滤：显式按当前租户查，他租户的同名用户不命中
                    AppUser u = users.selectOne(new LambdaQueryWrapper<AppUser>()
                            .eq(AppUser::getTenantId, TenantContext.require()).eq(AppUser::getUsername, assignee));
                    empty = u == null;
                    assigneeUserId = u == null ? null : u.getId();
                }
            }
        }
        return new AlarmQuery(st, severityFilter, typeFilter, from, to, productId, deviceId, unassigned, assigneeUserId,
                scope, empty);
    }

    /**
     * 导出用（V0.6-B spec 4.3）：与 {@link #list} 同一筛选的告警条数。
     */
    public long count(AlarmQuery query) {
        // 计数不带 ORDER BY（PostgreSQL 不允许聚合与未分组列的排序并存）
        return query.empty() ? 0 : BatchAccess.withPermission(READ, () -> alarms.selectCount(wrapper(query)));
    }

    /**
     * 导出用（V0.6-B spec 4.3）：按列表顺序（开启时刻倒序、id 倒序）取游标之后的至多 {@code size} 条视图（键集分页，不计数）。
     *
     * @param after 上一页最后一条；null 取第一页
     */
    public List<AlarmView> page(AuthPrincipal actor, AlarmQuery query, Cursor after, int size) {
        if (query.empty()) {
            return List.of();
        }
        LambdaQueryWrapper<AlarmEntity> q = wrapper(query);
        if (after != null) {
            q.and(w -> w.lt(AlarmEntity::getOpenedAt, after.openedAt())
                    .or(x -> x.eq(AlarmEntity::getOpenedAt, after.openedAt()).lt(AlarmEntity::getId, after.id())));
        }
        ordered(q);
        Page<AlarmEntity> result = BatchAccess.withPermission(READ,
                () -> alarms.selectPage(new Page<>(1, size, false), q));
        return views(result.getRecords(), actor.role());
    }

    /** 列表顺序：开启时刻倒序，同一时刻 id 倒序。 */
    private static void ordered(LambdaQueryWrapper<AlarmEntity> q) {
        q.orderByDesc(AlarmEntity::getOpenedAt).orderByDesc(AlarmEntity::getId);
    }

    /**
     * 由解析后的筛选构造查询条件（不含排序，不访问数据库）；调用者的 alarm.read 设备范围取自当前授权上下文。
     * 调用方须先判断 {@code empty}。
     */
    private LambdaQueryWrapper<AlarmEntity> wrapper(AlarmQuery f) {
        LambdaQueryWrapper<AlarmEntity> q = new LambdaQueryWrapper<AlarmEntity>()
                .in(!f.severities().isEmpty(), AlarmEntity::getSeverity,
                        f.severities().stream().map(Severity::name).sorted().toList())
                .eq(f.type() != null, AlarmEntity::getRuleType, f.type() == null ? null : f.type().name())
                .ge(f.from() != null, AlarmEntity::getOpenedAt, f.from() == null ? null : time(f.from()))
                .lt(f.to() != null, AlarmEntity::getOpenedAt, f.to() == null ? null : time(f.to()))
                .eq(f.productId() != null, AlarmEntity::getProductId, f.productId())
                .eq(f.deviceId() != null, AlarmEntity::getDeviceId, f.deviceId())
                .eq(f.assigneeUserId() != null, AlarmEntity::getAssigneeUserId, f.assigneeUserId())
                .isNull(f.unassigned(), AlarmEntity::getAssigneeUserId);
        switch (f.state()) {
            case OPEN_OR_UNACKED -> q.isNull(AlarmEntity::getClosedAt);
            case ACTIVE -> q.eq(AlarmEntity::getStatus, "ACTIVE");
            case UNACKED -> q.eq(AlarmEntity::getStatus, "RECOVERED").isNull(AlarmEntity::getAckedAt);
            case CLOSED -> q.isNotNull(AlarmEntity::getClosedAt);
            case ALL -> { }
        }
        if (f.scope() != null) {
            // 子查询只含数据库读到的数字 id 与可信的租户 id（见 OrganizationScope.deviceIdSubquery），拼接安全
            q.inSql(AlarmEntity::getDeviceId, f.scope().deviceIdSubquery(TenantContext.require()));
        }
        AuthorizationContext.State auth = AuthorizationContext.current();
        if (auth != null && !auth.scope().tenantPermission(READ)) {
            // 谓词只含数据库读到的数字 id（见 AuthorizedScope.predicate），拼接安全
            String predicate = auth.scope().predicate("device", "azd", READ);
            q.inSql(AlarmEntity::getDeviceId, "select azd.id from device azd where azd.tenant_id = "
                    + auth.scope().tenant() + (predicate == null ? "" : " and (" + predicate + ")"));
        }
        return q;
    }

    /** 首页：活跃告警按级别的条数。 */
    public Map<String, Long> activeBySeverity() {
        return grouped("severity", q -> q.eq("status", "ACTIVE")).entrySet().stream()
                .collect(Collectors.toMap(e -> (String) e.getKey(), Map.Entry::getValue));
    }

    /** 首页：活跃告警按设备 id 的条数。 */
    public Map<Long, Long> activeByDevice() {
        return byNumber(grouped("device_id", q -> q.eq("status", "ACTIVE")));
    }

    /** 首页：某时刻（毫秒）以来新增的告警，按设备 id 计数。 */
    public Map<Long, Long> openedByDevice(long from) {
        return byNumber(grouped("device_id", q -> q.ge("opened_at", time(from))));
    }

    /** 首页：某时刻（毫秒）以来新增的告警，按天（自 1970 年起的天数，加上给定的时区偏移秒数）计数。 */
    public Map<Long, Long> openedByDay(long from, long offsetSeconds) {
        return byNumber(grouped("floor((extract(epoch from opened_at) + " + offsetSeconds + ") / 86400)",
                q -> q.ge("opened_at", time(from))));
    }

    private static Map<Long, Long> byNumber(Map<Object, Long> counts) {
        return counts.entrySet().stream().collect(Collectors.toMap(e -> ((Number) e.getKey()).longValue(), Map.Entry::getValue));
    }

    /** 按一个表达式（只由本类给出，不含外部输入）分组计数，范围与告警列表相同。 */
    private Map<Object, Long> grouped(String expression, Consumer<QueryWrapper<AlarmEntity>> filter) {
        QueryWrapper<AlarmEntity> q = new QueryWrapper<AlarmEntity>().select(expression + " as k", "count(*) as n");
        filter.accept(q);
        AuthorizationContext.State auth = AuthorizationContext.current();
        if (auth != null && !auth.scope().tenantPermission(READ)) {
            // 谓词只含数据库读到的数字 id（见 AuthorizedScope.predicate），拼接安全
            String predicate = auth.scope().predicate("device", "azd", READ);
            q.inSql("device_id", "select azd.id from device azd where azd.tenant_id = "
                    + auth.scope().tenant() + (predicate == null ? "" : " and (" + predicate + ")"));
        }
        q.groupBy(expression);
        return BatchAccess.withPermission(READ, () -> alarms.selectMaps(q)).stream()
                .collect(Collectors.toMap(m -> m.get("k"), m -> ((Number) m.get("n")).longValue()));
    }

    /**
     * 告警详情：告警、时间线、通知记录与邮件通道是否已配置。不存在、其他租户或设备不在调用者 alarm.read 范围内一律 404。
     */
    public AlarmDetail get(AuthPrincipal actor, long id) {
        AlarmEntity a = alarms.selectById(id);
        if (a == null || visibleDevice(a.getDeviceId(), READ) == null) {
            throw alarmNotFound();
        }
        List<EventView> timeline = events.selectList(new LambdaQueryWrapper<AlarmEventEntity>()
                        .eq(AlarmEventEntity::getAlarmId, id).orderByAsc(AlarmEventEntity::getAt)
                        .orderByAsc(AlarmEventEntity::getId)).stream()
                .map(e -> new EventView(e.getKind(), e.getAt(), e.getValue(), e.getMessage(), e.getActorName(),
                        e.getNote())).toList();
        List<NotificationView> sent = notifications.selectList(new LambdaQueryWrapper<AlarmNotificationEntity>()
                        .eq(AlarmNotificationEntity::getAlarmId, id).orderByAsc(AlarmNotificationEntity::getCreatedAt)
                        .orderByAsc(AlarmNotificationEntity::getId)).stream()
                .map(n -> new NotificationView(n.getEvent(), n.getStatus(), n.getCreatedAt(), n.getSentAt(),
                        n.getAttempts() == null ? 0 : n.getAttempts(), n.getLastError())).toList();
        return new AlarmDetail(views(List.of(a), actor.role()).getFirst(), timeline, sent, channel.configured());
    }

    /**
     * 批量确认。逐条先查设备是否在调用者 alarm.ack 范围内，范围外或不存在的列入 {@code skipped}（不改）；已确认的列入
     * {@code alreadyAcked}（不重复记事件）；新确认的写 ACKNOWLEDGED 事件（带备注与操作人），已恢复的同时关闭并写 CLOSED。
     * 整个请求一个事务。
     *
     * @throws ApiException 400 {@code INVALID_REQUEST}（空列表、备注过长、含空 id）、400 {@code TOO_MANY_IDS}（超过 100 个）
     */
    public AckResult ack(AuthPrincipal actor, AckRequest r) {
        if (r == null || r.ids() == null || r.ids().isEmpty() || r.ids().stream().anyMatch(java.util.Objects::isNull)) {
            throw ApiException.badRequest("INVALID_REQUEST", "alarmIdsEmpty");
        }
        if (r.ids().size() > MAX_ACK_IDS) {
            throw ApiException.badRequest("TOO_MANY_IDS", "acknowledge", MAX_ACK_IDS);
        }
        String note = r.note() == null || r.note().isBlank() ? null : r.note().strip();
        if (note != null && note.codePointCount(0, note.length()) > MAX_NOTE) {
            throw ApiException.badRequest("INVALID_REQUEST", "noteTooLong", MAX_NOTE);
        }
        // 按 id 升序逐行更新（加行锁）：两个请求以不同顺序确认同一批告警时不互相死锁
        Set<Long> ids = new TreeSet<>(r.ids());
        AckResult result = tx.execute(status -> {
            Map<Long, AlarmEntity> found = alarms.selectBatchIds(ids).stream()
                    .collect(Collectors.toMap(AlarmEntity::getId, Function.identity()));
            List<Long> deviceIds = found.values().stream().map(AlarmEntity::getDeviceId).distinct().toList();
            // 设备按 alarm.ack 范围读取：范围外的设备读不到，其告警列入 skipped
            Set<Long> allowed = deviceIds.isEmpty() ? Set.of() : BatchAccess.withPermission(ACK,
                    () -> devices.selectBatchIds(deviceIds)).stream().map(Device::getId).collect(Collectors.toSet());
            OffsetDateTime now = OffsetDateTime.now(clock);
            List<Long> acked = new ArrayList<>();
            List<Long> already = new ArrayList<>();
            List<Long> skipped = new ArrayList<>();
            for (long id : ids) {
                AlarmEntity a = found.get(id);
                if (a == null || !allowed.contains(a.getDeviceId())) {
                    skipped.add(id);
                } else if (alarms.acknowledge(id, now, actor.username(), note) == 0) {
                    already.add(id);
                } else {
                    event(a, "ACKNOWLEDGED", now, actor.username(), note);
                    OffsetDateTime closedAt = alarms.selectById(id).getClosedAt();
                    if (closedAt != null) {
                        event(a, "CLOSED", closedAt, null, null);
                    }
                    acked.add(id);
                }
            }
            return new AckResult(acked, already, skipped);
        });
        log.info("Alarms acknowledged: count={} alreadyAcked={} skipped={} user={}", result.acked().size(),
                result.alreadyAcked().size(), result.skipped().size(), actor.username());
        return result;
    }

    private void event(AlarmEntity a, String kind, OffsetDateTime at, String actor, String note) {
        AlarmEventEntity e = new AlarmEventEntity();
        e.setTenantId(a.getTenantId());
        e.setAlarmId(a.getId());
        e.setKind(kind);
        e.setAt(at);
        e.setActorName(actor);
        e.setNote(note);
        events.insert(e);
    }

    /** 调用者在给定权限范围内可见的设备，范围外或不存在返回 null（读取随请求授权上下文被 SQL 范围拦截器过滤）。 */
    private Device visibleDevice(long deviceId, String permission) {
        return BatchAccess.withPermission(permission, () -> devices.selectById(deviceId));
    }

    /** 批量组装视图：设备、站点、产品、指派人各一次批量查询；canAck 按设备所在项目 / 站点计算。 */
    private List<AlarmView> views(List<AlarmEntity> rows, String role) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> deviceIds = rows.stream().map(AlarmEntity::getDeviceId).distinct().toList();
        Map<Long, Device> deviceById = AlarmRuleService.unscoped(() -> devices.selectBatchIds(deviceIds)).stream()
                .collect(Collectors.toMap(Device::getId, Function.identity()));
        List<Long> siteIds = deviceById.values().stream().map(Device::getSiteId).filter(java.util.Objects::nonNull)
                .distinct().toList();
        Map<Long, Site> siteById = siteIds.isEmpty() ? Map.of()
                : AlarmRuleService.unscoped(() -> sites.selectBatchIds(siteIds)).stream()
                .collect(Collectors.toMap(Site::getId, Function.identity()));
        Map<Long, Product> productById = products.selectBatchIds(rows.stream().map(AlarmEntity::getProductId)
                .distinct().toList()).stream().collect(Collectors.toMap(Product::getId, Function.identity()));
        List<Long> assigneeIds = rows.stream().map(AlarmEntity::getAssigneeUserId).filter(java.util.Objects::nonNull)
                .distinct().toList();
        // app_user 不受租户拦截器过滤：显式带当前租户（指派人同租户由指派接口保证，这里再兜一层）
        Map<Long, AppUser> userById = assigneeIds.isEmpty() ? Map.of()
                : users.selectList(new LambdaQueryWrapper<AppUser>().eq(AppUser::getTenantId, TenantContext.require())
                        .in(AppUser::getId, assigneeIds)).stream()
                .collect(Collectors.toMap(AppUser::getId, Function.identity()));
        AuthorizationContext.State auth = AuthorizationContext.current();
        List<AlarmView> out = new ArrayList<>(rows.size());
        for (AlarmEntity a : rows) {
            Device d = deviceById.get(a.getDeviceId());
            Site s = d == null || d.getSiteId() == null ? null : siteById.get(d.getSiteId());
            Product p = productById.get(a.getProductId());
            AppUser assignee = a.getAssigneeUserId() == null ? null : userById.get(a.getAssigneeUserId());
            boolean canAck = auth == null ? Roles.TENANT_ADMIN.equals(role)
                    : s != null && BatchAccess.allows(auth.scope(), ACK, s.getProjectId(), s.getId());
            out.add(new AlarmView(a.getId(), a.getRuleId(), a.getRuleName(), a.getRuleType(), a.getSeverity(),
                    p == null ? null : p.getProductKey(), p == null ? null : p.getName(),
                    d == null ? null : d.getDeviceKey(), d == null ? null : d.getName(), s == null ? null : s.getName(),
                    state(a), a.getStatus(), a.getOpenedAt(), a.getOpenValue(), a.getOpenMessage(), a.getRecoveredAt(),
                    a.getRecoverValue(), a.getRecoverReason(), a.getAckedAt(), a.getAckedByName(), a.getAckNote(),
                    a.getClosedAt(), canAck,
                    assignee == null ? null : new UserRef(assignee.getUsername(), assignee.getDisplayName()),
                    assignee == null ? null : a.getAssignedAt(), a.getClosedByName()));
        }
        return out;
    }

    /** 告警不存在（含其他租户、设备不在调用者范围内）：码与文字一致，不暴露存在性。 */
    static ApiException alarmNotFound() {
        return ApiException.notFound("ALARM_NOT_FOUND");
    }

    /** 视图状态：ACTIVE（库中活跃）、CLOSED（有关闭时刻）、其余已恢复的为 UNACKED。 */
    static String state(AlarmEntity a) {
        if ("ACTIVE".equals(a.getStatus())) {
            return "ACTIVE";
        }
        return a.getClosedAt() != null ? "CLOSED" : "UNACKED";
    }

    private static OffsetDateTime time(long millis) {
        return OffsetDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String value, Function<String, ApiException> invalid) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException e) {
            throw invalid.apply(value);
        }
    }
}
