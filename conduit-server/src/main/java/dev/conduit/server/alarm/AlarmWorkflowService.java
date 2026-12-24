package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.alarm.AlarmDtos.AssignRequest;
import dev.conduit.server.alarm.AlarmDtos.CommentRequest;
import dev.conduit.server.alarm.AlarmDtos.EventView;
import dev.conduit.server.alarm.AlarmDtos.HandleRequest;
import dev.conduit.server.alarm.AlarmDtos.HandleResult;
import dev.conduit.server.alarm.AlarmDtos.Skipped;
import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AppUserMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchAccess;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 告警处理（V0.6-B spec 3.2～3.4）：指派、评论、手工关闭、重新打开。与 {@link AlarmService#ack} 同一套规则：
 * 权限一律是告警设备上的 {@code alarm.ack}（设备按该权限范围读取，范围外与不存在不区分）；批量操作整个请求一个事务，
 * 按 id 升序逐行加锁（{@code select … for update}）后按锁住的最新状态判断，两个请求以不同顺序处理同一批告警时不互相死锁。
 *
 * <p><b>手工关闭</b>：活跃的记为已恢复（{@code recover_reason = MANUAL}），未确认的补确认，写关闭时刻与关闭人；
 * <b>不写发件箱、不改处理器状态</b>——规则条件仍满足时处理器认为告警「开着」，要等条件先不满足（此时库中没有活跃告警，
 * {@link AlarmWriter#recover} 只写键行）再满足才会再开，与清理任务恢复的语义相同。
 * <p><b>重新打开</b>：只对已关闭的告警，清确认与关闭字段，状态保持 RECOVERED（视图为待确认），指派保留；不恢复为活跃。
 * <p><b>指派</b>：被指派人须同租户、启用且对告警设备有 {@code alarm.read}（事务前按站点批量判断，{@link AlarmAssigneeService#receivableSites}），
 * 否则逐条 ASSIGNEE_NO_ACCESS；改变时写 ASSIGNED / UNASSIGNED 事件，被指派人不是操作人、已填邮箱且开着告警邮件时
 * 每条写一行发件箱 {@code event = ASSIGNED}（{@code rule_id} 为空，发送由发件箱发送器负责）。
 * <p><b>评论</b>：1～1000 个字符，每条告警最多 500 条，已关闭的也可评论。
 * <p>每次操作一行 INFO（条数或告警 id、操作人），不记备注与正文。
 */
@Service
public class AlarmWorkflowService {

    private static final Logger log = LoggerFactory.getLogger(AlarmWorkflowService.class);

    /** 评论正文上限（码点）。 */
    static final int MAX_COMMENT = 1000;
    /** 每条告警的评论条数上限，防止时间线无界增长。 */
    static final int MAX_COMMENTS = 500;
    /** 手工关闭时 RECOVERED 事件的说明。 */
    static final String MANUAL_CLOSE_MESSAGE = "手工关闭";

    private final AlarmMapper alarms;
    private final AlarmEventMapper events;
    private final DeviceMapper devices;
    private final AppUserMapper users;
    private final AlarmNotificationMapper notifications;
    private final AlarmAssigneeService assignees;
    private final TransactionTemplate tx;
    private final Clock clock;

    public AlarmWorkflowService(AlarmMapper alarms, AlarmEventMapper events, DeviceMapper devices, AppUserMapper users,
                                AlarmNotificationMapper notifications, AlarmAssigneeService assignees,
                                TransactionTemplate tx, Clock clock) {
        this.alarms = alarms;
        this.events = events;
        this.devices = devices;
        this.users = users;
        this.notifications = notifications;
        this.assignees = assignees;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * 给一条告警加评论（写 COMMENT 事件，{@code note} = 正文、{@code actor_name} = 操作人）。已关闭的告警也可评论。
     * 计数与插入在告警行锁内完成，并发评论不会超过上限。
     *
     * @return 新写入的时间线事件
     * @throws ApiException 400 {@code INVALID_REQUEST}（正文为空、空白或超过 1000 个字符）、404（不存在、其他租户或设备不在
     *                      调用者 alarm.ack 范围）、409 {@code TOO_MANY_COMMENTS}（已有 500 条评论）
     */
    public EventView comment(AuthPrincipal actor, long id, CommentRequest r) {
        String text = r == null || r.text() == null ? "" : r.text().strip();
        if (text.isEmpty()) {
            throw ApiException.badRequest("INVALID_REQUEST", "commentEmpty");
        }
        if (text.codePointCount(0, text.length()) > MAX_COMMENT) {
            throw ApiException.badRequest("INVALID_REQUEST", "commentTooLong", MAX_COMMENT);
        }
        // 先不加锁读取并检查设备范围，范围外与不存在都在加锁之前 404
        AlarmEntity found = alarms.selectById(id);
        if (found == null
                || BatchAccess.withPermission(AlarmService.ACK, () -> devices.selectById(found.getDeviceId())) == null) {
            throw AlarmService.alarmNotFound();
        }
        EventView view = tx.execute(status -> {
            AlarmEntity a = alarms.selectForUpdate(id);
            if (a == null) {
                throw AlarmService.alarmNotFound();
            }
            long count = events.selectCount(new LambdaQueryWrapper<AlarmEventEntity>()
                    .eq(AlarmEventEntity::getAlarmId, id).eq(AlarmEventEntity::getKind, "COMMENT"));
            if (count >= MAX_COMMENTS) {
                throw ApiException.of(HttpStatus.CONFLICT, "TOO_MANY_COMMENTS", null, MAX_COMMENTS);
            }
            AlarmEventEntity e = event(a, "COMMENT", OffsetDateTime.now(clock), null, actor.username(), text);
            return new EventView(e.getKind(), e.getAt(), e.getValue(), e.getMessage(), e.getActorName(), e.getNote());
        });
        log.info("Alarm comment added: alarm={} user={}", id, actor.username());
        return view;
    }

    /**
     * 批量手工关闭。逐条：不存在或范围外 → {@code skipped}（NOT_FOUND）；已关闭 → {@code skipped}（CLOSED）；
     * 其余在同一事务内按原状态写 RECOVERED（活跃的，说明「手工关闭」）、ACKNOWLEDGED（未确认的，备注 = note）、
     * CLOSED（操作人与备注）事件。不写通知。
     *
     * @throws ApiException 400 {@code INVALID_REQUEST}（空列表、含空 id、备注缺省 / 空白 / 超过 256 个字符）、
     *                      400 {@code TOO_MANY_IDS}（超过 100 个）
     */
    public HandleResult close(AuthPrincipal actor, HandleRequest r) {
        String note = validate(r,
                () -> ApiException.badRequest("TOO_MANY_IDS", "close", AlarmService.MAX_ACK_IDS),
                () -> ApiException.badRequest("INVALID_REQUEST", "closeNoteRequired"));
        HandleResult result = tx.execute(status -> {
            OffsetDateTime now = OffsetDateTime.now(clock);
            return each(r.ids(), (a, device, changed, unchanged, skipped) -> {
                if (a.getClosedAt() != null) {
                    skipped.add(new Skipped(a.getId(), "CLOSED"));
                    return;
                }
                expectOne(alarms.closeManually(a.getId(), now, actor.username(), note), a.getId());
                if ("ACTIVE".equals(a.getStatus())) {
                    event(a, "RECOVERED", now, MANUAL_CLOSE_MESSAGE, actor.username(), null);
                }
                if (a.getAckedAt() == null) {
                    event(a, "ACKNOWLEDGED", now, null, actor.username(), note);
                }
                event(a, "CLOSED", now, null, actor.username(), note);
                changed.add(a.getId());
            });
        });
        log.info("Alarms closed manually: count={} skipped={} user={}", result.changed().size(),
                result.skipped().size(), actor.username());
        return result;
    }

    /**
     * 批量重新打开。逐条：不存在或范围外 → {@code skipped}（NOT_FOUND）；未关闭 → {@code skipped}（NOT_CLOSED）；
     * 其余清确认与关闭字段、写 REOPENED 事件（操作人与备注）。状态保持 RECOVERED，指派保留。
     *
     * @throws ApiException 同 {@link #close}
     */
    public HandleResult reopen(AuthPrincipal actor, HandleRequest r) {
        String note = validate(r,
                () -> ApiException.badRequest("TOO_MANY_IDS", "reopen", AlarmService.MAX_ACK_IDS),
                () -> ApiException.badRequest("INVALID_REQUEST", "reopenNoteRequired"));
        HandleResult result = tx.execute(status -> {
            OffsetDateTime now = OffsetDateTime.now(clock);
            return each(r.ids(), (a, device, changed, unchanged, skipped) -> {
                if (a.getClosedAt() == null) {
                    skipped.add(new Skipped(a.getId(), "NOT_CLOSED"));
                    return;
                }
                expectOne(alarms.reopen(a.getId()), a.getId());
                event(a, "REOPENED", now, null, actor.username(), note);
                changed.add(a.getId());
            });
        });
        log.info("Alarms reopened: count={} skipped={} user={}", result.changed().size(), result.skipped().size(),
                actor.username());
        return result;
    }

    /**
     * 批量指派或取消指派（{@code assignee} 为 null / 空白）。被指派人先整体校验：不存在、停用或不属于本租户 400
     * {@code ASSIGNEE_NOT_FOUND}（整次拒绝）。之后逐条：不存在或范围外 → NOT_FOUND；已关闭 → CLOSED；指派人未变 → unchanged；
     * 被指派人看不到该设备的告警 → ASSIGNEE_NO_ACCESS；其余写指派人与时刻、ASSIGNED（{@code value} = 被指派人用户名、
     * {@code note} = 备注）或 UNASSIGNED（{@code value} = 原指派人用户名）事件，按需写指派邮件的发件箱行。整个请求一个事务。
     *
     * @throws ApiException 400 {@code INVALID_REQUEST}（空列表、含空 id、备注超过 256 个字符）、400 {@code TOO_MANY_IDS}、
     *                      400 {@code ASSIGNEE_NOT_FOUND}
     */
    public HandleResult assign(AuthPrincipal actor, AssignRequest r) {
        if (r == null || r.ids() == null || r.ids().isEmpty() || r.ids().stream().anyMatch(Objects::isNull)) {
            throw ApiException.badRequest("INVALID_REQUEST", "alarmIdsEmpty");
        }
        if (r.ids().size() > AlarmService.MAX_ACK_IDS) {
            throw ApiException.badRequest("TOO_MANY_IDS", "assign", AlarmService.MAX_ACK_IDS);
        }
        String note = r.note() == null || r.note().isBlank() ? null : r.note().strip();
        if (note != null && note.codePointCount(0, note.length()) > AlarmService.MAX_NOTE) {
            throw ApiException.badRequest("INVALID_REQUEST", "noteTooLong", AlarmService.MAX_NOTE);
        }
        AppUser target = null;
        if (r.assignee() != null && !r.assignee().isBlank()) {
            // app_user 不受租户拦截器过滤：显式按当前租户查，他租户的同名用户视为不存在
            target = users.selectOne(new LambdaQueryWrapper<AppUser>()
                    .eq(AppUser::getTenantId, TenantContext.require()).eq(AppUser::getUsername, r.assignee().strip()));
            if (target == null || !AppUser.ACTIVE.equals(target.getStatus())) {
                throw ApiException.badRequest("ASSIGNEE_NOT_FOUND");
            }
        }
        AppUser assignee = target;
        // 被指派人能否接收：事务前按告警设备的不同站点各判断一次（授权只解析一次），不在加锁循环里逐条回源
        Map<Long, Boolean> receivable = assignee == null ? Map.of() : receivableSites(assignee, r.ids());
        boolean mail = assignee != null && assignee.getId() != actor.userId() && assignee.getEmail() != null
                && !assignee.getEmail().isBlank() && !Boolean.FALSE.equals(assignee.getAlarmEmailEnabled());
        HandleResult result = tx.execute(status -> {
            OffsetDateTime now = OffsetDateTime.now(clock);
            return each(r.ids(), (a, device, changed, unchanged, skipped) -> {
                if (a.getClosedAt() != null) {
                    skipped.add(new Skipped(a.getId(), "CLOSED"));
                    return;
                }
                Long current = a.getAssigneeUserId();
                if (Objects.equals(current, assignee == null ? null : assignee.getId())) {
                    unchanged.add(a.getId());
                    return;
                }
                if (assignee != null && !receivable(receivable, assignee, device)) {
                    skipped.add(new Skipped(a.getId(), "ASSIGNEE_NO_ACCESS"));
                    return;
                }
                if (assignee == null) {
                    expectOne(alarms.assign(a.getId(), null, null), a.getId());
                    AppUser previous = users.selectOne(new LambdaQueryWrapper<AppUser>()
                            .eq(AppUser::getTenantId, a.getTenantId()).eq(AppUser::getId, current));
                    event(a, "UNASSIGNED", now, previous == null ? null : previous.getUsername(), null,
                            actor.username(), note);
                } else {
                    expectOne(alarms.assign(a.getId(), assignee.getId(), now), a.getId());
                    event(a, "ASSIGNED", now, assignee.getUsername(), null, actor.username(), note);
                    if (mail) {
                        assignedNotification(a, assignee.getId(), actor.username(), note);
                    }
                }
                changed.add(a.getId());
            });
        });
        log.info("Alarms assigned: count={} unchanged={} skipped={} assignee={} user={}", result.changed().size(),
                result.unchanged().size(), result.skipped().size(), assignee == null ? "-" : assignee.getUsername(),
                actor.username());
        return result;
    }

    /** 预取：请求中告警（按租户过滤）的设备（按 alarm.ack 范围）所在站点上，被指派人能否接收。 */
    private Map<Long, Boolean> receivableSites(AppUser assignee, List<Long> ids) {
        List<Long> deviceIds = alarms.selectBatchIds(new TreeSet<>(ids)).stream().map(AlarmEntity::getDeviceId)
                .distinct().toList();
        if (deviceIds.isEmpty()) {
            return Map.of();
        }
        List<Device> devs = BatchAccess.withPermission(AlarmService.ACK, () -> devices.selectBatchIds(deviceIds));
        return assignees.receivableSites(assignee, devs);
    }

    /** 查预取结果；设备在预取后才换到别的站点（结果中没有）时单独回源判断一次。 */
    private boolean receivable(Map<Long, Boolean> receivable, AppUser assignee, Device device) {
        if (device.getSiteId() == null) {
            return false;
        }
        Boolean ok = receivable.get(device.getSiteId());
        return ok != null ? ok : assignees.canReceive(assignee.getId(), device);
    }

    /**
     * 写一行指派邮件的发件箱：{@code rule_id} 为空（不参与按（规则，设备）的合并），收件人固定为被指派人；
     * {@code next_attempt_at} 与 {@code created_at} 取列缺省值。
     */
    private void assignedNotification(AlarmEntity a, long recipientUserId, String by, String note) {
        AlarmNotificationEntity n = new AlarmNotificationEntity();
        n.setTenantId(a.getTenantId());
        n.setAlarmId(a.getId());
        n.setDeviceId(a.getDeviceId());
        n.setEvent("ASSIGNED");
        n.setStatus("PENDING");
        n.setAttempts(0);
        n.setRecipientUserId(recipientUserId);
        n.setAssignedByName(by);
        n.setAssignNote(note);
        notifications.insert(n);
    }

    /** 对一条已锁定、在范围内的告警执行的处理；{@code device} 为告警设备（已按 alarm.ack 范围读到）。 */
    @FunctionalInterface
    private interface Handler {
        void handle(AlarmEntity locked, Device device, List<Long> changed, List<Long> unchanged, List<Skipped> skipped);
    }

    /**
     * 按 id 升序逐条加锁后交给处理器；设备按 alarm.ack 范围一次批量读取，不存在或范围外的列入 NOT_FOUND。须在事务内调用。
     */
    private HandleResult each(List<Long> requested, Handler handler) {
        Set<Long> ids = new TreeSet<>(requested);
        Map<Long, AlarmEntity> found = alarms.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(AlarmEntity::getId, Function.identity()));
        List<Long> deviceIds = found.values().stream().map(AlarmEntity::getDeviceId).distinct().toList();
        // 设备按 alarm.ack 范围读取：范围外的设备读不到，其告警列入 NOT_FOUND
        Map<Long, Device> allowed = deviceIds.isEmpty() ? Map.of() : BatchAccess.withPermission(AlarmService.ACK,
                () -> devices.selectBatchIds(deviceIds)).stream().collect(Collectors.toMap(Device::getId, Function.identity()));
        List<Long> changed = new ArrayList<>();
        List<Long> unchanged = new ArrayList<>();
        List<Skipped> skipped = new ArrayList<>();
        for (long id : ids) {
            AlarmEntity a = found.get(id);
            AlarmEntity locked = a == null || !allowed.containsKey(a.getDeviceId()) ? null : alarms.selectForUpdate(id);
            if (locked == null) {
                skipped.add(new Skipped(id, "NOT_FOUND"));
            } else {
                handler.handle(locked, allowed.get(locked.getDeviceId()), changed, unchanged, skipped);
            }
        }
        return new HandleResult(changed, unchanged, skipped);
    }

    /**
     * 校验批量处理请求，返回去首尾空白后的备注。
     *
     * @param tooMany      超过上限时抛出的异常（各操作的句子不同）
     * @param noteRequired 备注缺省或空白时抛出的异常
     */
    private static String validate(HandleRequest r, Supplier<ApiException> tooMany,
                                   Supplier<ApiException> noteRequired) {
        if (r == null || r.ids() == null || r.ids().isEmpty() || r.ids().stream().anyMatch(Objects::isNull)) {
            throw ApiException.badRequest("INVALID_REQUEST", "alarmIdsEmpty");
        }
        if (r.ids().size() > AlarmService.MAX_ACK_IDS) {
            throw tooMany.get();
        }
        String note = r.note() == null ? "" : r.note().strip();
        if (note.isEmpty()) {
            throw noteRequired.get();
        }
        if (note.codePointCount(0, note.length()) > AlarmService.MAX_NOTE) {
            throw ApiException.badRequest("INVALID_REQUEST", "noteTooLong", AlarmService.MAX_NOTE);
        }
        return note;
    }

    /** 行已锁定且状态已判定，条件 UPDATE 必须恰好改 1 行；否则说明锁或状态判断有误，抛出以回滚整个请求。 */
    private static void expectOne(int updated, long id) {
        if (updated != 1) {
            throw new IllegalStateException("Alarm " + id + " expected 1 updated row but was " + updated);
        }
    }

    /** 写一条时间线事件并返回（id 已回填）。 */
    private AlarmEventEntity event(AlarmEntity a, String kind, OffsetDateTime at, String message, String actor,
                                   String note) {
        return event(a, kind, at, null, message, actor, note);
    }

    /** 写一条带取值（指派事件的用户名）的时间线事件并返回。 */
    private AlarmEventEntity event(AlarmEntity a, String kind, OffsetDateTime at, String value, String message,
                                   String actor, String note) {
        AlarmEventEntity e = new AlarmEventEntity();
        e.setValue(value);
        e.setTenantId(a.getTenantId());
        e.setAlarmId(a.getId());
        e.setKind(kind);
        e.setAt(at);
        e.setMessage(message);
        e.setActorName(actor);
        e.setNote(note);
        events.insert(e);
        return e;
    }
}
