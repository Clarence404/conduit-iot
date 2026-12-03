package dev.conduit.server.batch;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.command.CommandDtos.IssueCommandRequest;
import dev.conduit.server.command.CommandService;
import dev.conduit.server.command.IssueOutcome;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.shadow.ShadowDtos.ShadowBatchOutcome;
import dev.conduit.server.shadow.ShadowService;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 批量任务的一轮执行（V0.4-A3 spec 5.2）：执行器对每个持有的任务每秒调用一次，在该任务的租户上下文中依次：
 * <ol>
 *   <li>读任务；任务已不存在（随产品删除）或租约已不是本实例 → 停止持有、不收尾；</li>
 *   <li>RUNNING / PAUSED 且到截止时间 → EXPIRED：未开始的设备记 SKIPPED(DEADLINE)，最近一次因不在线等待的记
 *       SKIPPED(OFFLINE_UNTIL_DEADLINE)；取消 / 到期后仍有待执行设备的（接口在有执行者时取消）由执行者收尾；</li>
 *   <li>宕机遗留补回（{@link BatchRecovery}）与结果推进（{@link BatchResultTracker}）；终态任务过了跟踪期即收口并释放租约，
 *       已没有需要推进的设备时也释放；</li>
 *   <li>非 RUNNING 的任务到此为止；</li>
 *   <li>检查执行身份（{@link BatchRunIdentity}），无权 → PAUSED(PERMISSION)；</li>
 *   <li>失败率：只统计上次「继续」之后结束的设备，样本 ≥ min_samples 且超过阈值 → PAUSED(THRESHOLD)；</li>
 *   <li>灰度：未人工继续过（{@code resumed_at} 为空）且已开始数达到首批台数、首批全部结束或「等上线」→ PAUSED(CANARY)；</li>
 *   <li>开始新设备：数量 = min(令牌, max_in_flight − 在途, 灰度剩余)；逐台预检 → 条件认领 → 调用 A1 / A2 → 回写 ref_id；</li>
 *   <li>没有待执行设备且没有在途设备 → COMPLETED（之后在跟踪期内继续推进「等上线」设备）。</li>
 * </ol>
 * <p><b>预检</b>（spec 4.3，执行器自己判断原因，不靠 A1 / A2 的返回码区分）：设备不存在 → SKIPPED(DEVICE_DELETED)；
 * 停用 → SKIPPED(DEVICE_DISABLED)；enforce 下执行身份对该设备无 device.command → SKIPPED(PERMISSION_REVOKED)；
 * 服务已删除 → FAILED(SERVICE_NOT_FOUND)；属性已不可写 → FAILED(PROPERTY_NOT_WRITABLE)。
 * <p><b>授权上下文</b>：enforce / read-only 下预检权限与调用 A1 / A2 期间设置 {@code AuthorizationContext(scope, device.command)}，
 * 调用结束即清除；本类自己的任务 / 设备记录读写不在授权上下文中进行（这两张表没有范围拦截）。
 * <p><b>并发安全</b>：所有写入都以「本实例持有未过期的租约」为条件（{@link BatchJobMapper#guard}），并在同一事务中先锁任务行再改设备记录；
 * 失去租约抛 {@link BatchLeaseLostException}。本类无每任务状态（结果游标在 {@link BatchResultTracker}），可被多个执行者共用。
 * <p>日志：完成、暂停（含原因）、到期、取消收尾各一行 INFO；每台设备 DEBUG；不记载荷值。
 */
@Component
public class BatchJobRound {

    private static final Logger log = LoggerFactory.getLogger(BatchJobRound.class);

    /** 设备 / 指令权限码：逐台检查与调用 A1 / A2 时的授权上下文。 */
    static final String DEVICE_COMMAND = "device.command";
    /** 原因码：INVOKE_SERVICE 设备不在线，稍后再试（到期时转 OFFLINE_UNTIL_DEADLINE）。 */
    static final String REASON_DEVICE_OFFLINE = "DEVICE_OFFLINE";
    /** 原因码：该设备未结束的指令已满，稍后再试。 */
    static final String REASON_TOO_MANY_PENDING = "TOO_MANY_PENDING";
    /** 原因码：服务已从物模型删除。 */
    static final String REASON_SERVICE_NOT_FOUND = "SERVICE_NOT_FOUND";
    /** 原因码：服务参数按当前物模型不合格。 */
    static final String REASON_INVALID_PARAMS = "INVALID_PARAMS";
    /** 原因码：属性已不可写。 */
    static final String REASON_PROPERTY_NOT_WRITABLE = "PROPERTY_NOT_WRITABLE";
    /** 原因码：期望值按当前物模型不合格（无更具体的码时）。 */
    static final String REASON_INVALID_VALUE = "INVALID_VALUE";

    private final BatchJobMapper jobs;
    private final BatchJobItemMapper items;
    private final DeviceMapper devices;
    private final CommandService commands;
    private final ShadowService shadows;
    private final BatchRunIdentity identity;
    private final BatchResultTracker tracker;
    private final BatchRecovery recovery;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final BatchProperties props;

    public BatchJobRound(BatchJobMapper jobs, BatchJobItemMapper items, DeviceMapper devices, CommandService commands,
                         ShadowService shadows, BatchRunIdentity identity, BatchResultTracker tracker,
                         BatchRecovery recovery, TransactionTemplate tx, Clock clock, BatchProperties props) {
        this.jobs = jobs;
        this.items = items;
        this.devices = devices;
        this.commands = commands;
        this.shadows = shadows;
        this.identity = identity;
        this.tracker = tracker;
        this.recovery = recovery;
        this.tx = tx;
        this.clock = clock;
        this.props = props;
    }

    /** 一轮之后执行器对该任务的处置。 */
    public enum Disposition {
        /** 继续持有，下一轮再来。 */
        KEEP,
        /** 已释放租约（终态任务的结果已收口或已无需推进），不再持有。 */
        RELEASED,
        /** 已失去租约或任务已不存在，不再持有、不收尾。 */
        LOST
    }

    /**
     * 一轮的结果。
     *
     * @param disposition 处置
     * @param state       本轮结束时的任务状态（LOST 时可能为 null）
     * @param rate        任务速率（供限速分配）
     */
    public record Outcome(Disposition disposition, BatchJobState state, int rate) {
        static Outcome lost() {
            return new Outcome(Disposition.LOST, null, 0);
        }
    }

    /**
     * 对一个任务执行一轮（在该任务的租户上下文中）。
     *
     * @param jobId    任务 id
     * @param tenantId 任务所属租户（认领时读到）
     * @param owner    本执行者标识
     * @param limiter  本执行者的限速器
     */
    public Outcome run(long jobId, long tenantId, String owner, BatchRateLimiter limiter) {
        try {
            return TenantContext.callAs(tenantId, () -> doRun(jobId, owner, limiter));
        } catch (BatchLeaseLostException e) {
            log.debug("Batch job {} lease lost during round, stopping without finishing", jobId);
            tracker.forget(jobId);
            return Outcome.lost();
        }
    }

    private Outcome doRun(long jobId, String owner, BatchRateLimiter limiter) {
        Instant now = now();
        BatchJob job = jobs.selectById(jobId);
        if (job == null) {
            log.info("Batch job vanished (product deleted?), releasing: id={} owner={}", jobId, owner);
            tracker.forget(jobId);
            return Outcome.lost();
        }
        if (!holds(job, owner, now)) {
            tracker.forget(jobId);
            return Outcome.lost();
        }
        // 2. 截止时间
        if (job.getState().active() && deadlinePassed(job, now)) {
            expire(job, owner, now);
            job = reload(jobId);
        }
        // 取消 / 到期后仍有待执行设备：收尾
        if ((job.getState() == BatchJobState.CANCELLED || job.getState() == BatchJobState.EXPIRED)
                && job.getPendingCount() > 0) {
            finalizePending(job, owner, now);
            job = reload(jobId);
        }
        // 3. 结果推进
        if (job.getRunningCount() > 0) {
            recovery.recover(job, owner, now);
        }
        tracker.advance(job, owner, now);
        job = reload(jobId);
        if (job.getState().terminal()) {
            return terminalRound(job, owner, now);
        }
        // 4. 非 RUNNING 到此为止
        if (job.getState() != BatchJobState.RUNNING) {
            return keep(job);
        }
        // 5. 执行身份
        BatchRunIdentity.Result who = identity.check(job);
        if (!who.allowed()) {
            pause(job, owner, now, PauseReason.PERMISSION, who.denied());
            return keep(reload(jobId));
        }
        // 6. 失败率
        if (thresholdExceeded(job)) {
            pause(job, owner, now, PauseReason.THRESHOLD, "failure rate over threshold");
            return keep(reload(jobId));
        }
        // 7. 灰度
        int inFlight = items.countInFlight(jobId);
        if (canaryReached(job, inFlight)) {
            pause(job, owner, now, PauseReason.CANARY, "canary batch finished");
            return keep(reload(jobId));
        }
        // 8. 开始新设备
        startDevices(job, who, owner, now, inFlight, limiter);
        // 9. 完成
        job = reload(jobId);
        if (job.getState() == BatchJobState.RUNNING && job.getPendingCount() == 0 && items.countInFlight(jobId) == 0) {
            OffsetDateTime at = odt(now());
            Integer done = tx.execute(status -> jobs.completeByOwner(jobId, owner, at));
            if (done != null && done == 1) {
                log.info("Batch job completed: id={} tenant={} total={} succeeded={} failed={} skipped={} unknown={} "
                                + "waitingOnline={}", jobId, job.getTenantId(), job.getTotal(), job.getSucceededCount(),
                        job.getFailedCount(), job.getSkippedCount(), job.getUnknownCount(), job.getRunningCount());
                job = reload(jobId);
            }
        }
        return keep(job);
    }

    /** 终态任务：跟踪期满则收口并释放；没有需要推进的设备时释放；否则继续持有。 */
    private Outcome terminalRound(BatchJob job, String owner, Instant now) {
        if (!now.isBefore(job.getTrackingUntil().toInstant())) {
            int closed = tracker.closeTracking(job, owner, now);
            release(job, owner);
            log.info("Batch job tracking closed: id={} tenant={} state={} closedAsUnknown={}", job.getId(),
                    job.getTenantId(), job.getState(), closed);
            return new Outcome(Disposition.RELEASED, job.getState(), job.getRate());
        }
        boolean rewritable = job.getType() == BatchJobType.INVOKE_SERVICE && items.countRewritable(job.getId()) > 0;
        if (job.getRunningCount() == 0 && job.getPendingCount() == 0 && !rewritable) {
            release(job, owner);
            log.debug("Batch job {} has nothing left to track, lease released", job.getId());
            return new Outcome(Disposition.RELEASED, job.getState(), job.getRate());
        }
        return keep(job);
    }

    private void release(BatchJob job, String owner) {
        release(job.getId(), owner);
    }

    /**
     * 释放租约（须在任务的租户上下文中调用）：终态任务结果已收口，或执行器正常停止。只在仍由 owner 持有时生效。
     */
    public void release(long jobId, String owner) {
        tracker.forget(jobId);
        tx.execute(status -> jobs.release(jobId, owner));
    }

    private static Outcome keep(BatchJob job) {
        return new Outcome(Disposition.KEEP, job.getState(), job.getRate());
    }

    private BatchJob reload(long jobId) {
        BatchJob job = jobs.selectById(jobId);
        if (job == null) {
            throw new BatchLeaseLostException(jobId);
        }
        return job;
    }

    /** 租约是否仍由本执行者持有且未过期（应用时钟）。 */
    static boolean holds(BatchJob job, String owner, Instant now) {
        return owner.equals(job.getLeaseOwner()) && job.getLeaseUntil() != null
                && job.getLeaseUntil().toInstant().isAfter(now);
    }

    /** 是否已到截止时间。 */
    static boolean deadlinePassed(BatchJob job, Instant now) {
        return !now.isBefore(job.getDeadline().toInstant());
    }

    /**
     * 失败率是否超过阈值：{@code 失败 / (成功 + 失败 + 结果未知)}，跳过不计；只统计上次「继续」之后结束的设备（减去基线）。
     * 结束台数少于 {@code min_samples_for_threshold} 不判；「超过」为严格大于。
     */
    static boolean thresholdExceeded(BatchJob job) {
        int succeeded = nz(job.getSucceededCount()) - nz(job.getThresholdBaseSucceeded());
        int failed = nz(job.getFailedCount()) - nz(job.getThresholdBaseFailed());
        int unknown = nz(job.getUnknownCount()) - nz(job.getThresholdBaseUnknown());
        int samples = Math.max(succeeded, 0) + Math.max(failed, 0) + Math.max(unknown, 0);
        if (samples < Math.max(nz(job.getMinSamplesForThreshold()), 1) || failed <= 0) {
            return false;
        }
        return (long) failed * 100 > (long) nz(job.getFailureThreshold()) * samples;
    }

    /** 灰度是否仍生效：设置了首批台数且未人工继续过（继续即视为灰度通过）。 */
    static boolean canaryActive(BatchJob job) {
        return nz(job.getCanarySize()) > 0 && job.getResumedAt() == null;
    }

    /** 已开始的设备数（不再是 PENDING 的，含预检跳过 / 失败的）。 */
    static int started(BatchJob job) {
        return nz(job.getTotal()) - nz(job.getPendingCount());
    }

    /**
     * 是否到灰度暂停：灰度生效、仍有待执行设备、已开始数达到首批台数，且首批中已没有在途设备（都已结束或「等上线」）。
     *
     * @param inFlight 当前在途数（RUNNING 且不是等上线）
     */
    static boolean canaryReached(BatchJob job, int inFlight) {
        return canaryActive(job) && nz(job.getPendingCount()) > 0 && started(job) >= nz(job.getCanarySize())
                && inFlight == 0;
    }

    /**
     * 本轮最多开始的设备数（不含令牌限制）：min(max_in_flight − 在途, 灰度剩余, result-batch)，不小于 0。
     *
     * @param inFlight 当前在途数
     * @param cap      每轮上限（result-batch）
     */
    static int startQuota(BatchJob job, int inFlight, int cap) {
        int room = nz(job.getMaxInFlight()) - inFlight;
        if (canaryActive(job)) {
            room = Math.min(room, nz(job.getCanarySize()) - started(job));
        }
        return Math.max(0, Math.min(room, cap));
    }

    private void pause(BatchJob job, String owner, Instant now, PauseReason reason, String why) {
        OffsetDateTime at = odt(now);
        Integer n = tx.execute(status -> jobs.pauseByOwner(job.getId(), owner, reason.name(), at));
        if (n != null && n == 1) {
            log.info("Batch job paused: id={} tenant={} reason={} detail={} succeeded={} failed={} unknown={}",
                    job.getId(), job.getTenantId(), reason, why, job.getSucceededCount(), job.getFailedCount(),
                    job.getUnknownCount());
        } else if (jobs.guard(job.getId(), owner, at) != 1) {
            throw new BatchLeaseLostException(job.getId());
        }
    }

    private void expire(BatchJob job, String owner, Instant now) {
        OffsetDateTime at = odt(now);
        int[] skipped = new int[2];
        Integer n = tx.execute(status -> {
            if (jobs.expireByOwner(job.getId(), owner, at) != 1) {
                return 0;
            }
            skipped[0] = items.skipPendingOffline(job.getId(), at);
            skipped[1] = items.skipPending(job.getId(), BatchJobItem.REASON_DEADLINE, at);
            int total = skipped[0] + skipped[1];
            if (total > 0) {
                jobs.movePendingToSkipped(job.getId(), total, at);
            }
            return 1;
        });
        if (n != null && n == 1) {
            log.info("Batch job expired: id={} tenant={} previousState={} offlineUntilDeadline={} notStarted={}",
                    job.getId(), job.getTenantId(), job.getState(), skipped[0], skipped[1]);
        } else if (jobs.guard(job.getId(), owner, at) != 1) {
            throw new BatchLeaseLostException(job.getId());
        }
    }

    /** 取消（有执行者时接口只改状态）或到期后仍待执行的设备：CANCELLED → SKIPPED(CANCELLED)，EXPIRED → SKIPPED(DEADLINE)。 */
    private void finalizePending(BatchJob job, String owner, Instant now) {
        OffsetDateTime at = odt(now);
        boolean cancelled = job.getState() == BatchJobState.CANCELLED;
        Integer n = tx.execute(status -> {
            if (jobs.guard(job.getId(), owner, at) != 1) {
                throw new BatchLeaseLostException(job.getId());
            }
            int offline = cancelled ? 0 : items.skipPendingOffline(job.getId(), at);
            int rest = items.skipPending(job.getId(),
                    cancelled ? BatchJobItem.REASON_CANCELLED : BatchJobItem.REASON_DEADLINE, at);
            if (offline + rest > 0) {
                jobs.movePendingToSkipped(job.getId(), offline + rest, at);
            }
            return offline + rest;
        });
        log.info("Batch job {} finalized: id={} tenant={} skipped={}", cancelled ? "cancel" : "expiry", job.getId(),
                job.getTenantId(), n);
    }

    /** 第 8 步：按配额取到期的待执行设备，逐台预检、认领、调用。 */
    private void startDevices(BatchJob job, BatchRunIdentity.Result who, String owner, Instant now, int inFlight,
                              BatchRateLimiter limiter) {
        int quota = startQuota(job, inFlight, props.resultBatch());
        if (quota <= 0) {
            return;
        }
        int granted = limiter.acquire(job.getId(), quota, now.toEpochMilli());
        if (granted <= 0) {
            return;
        }
        List<BatchJobItem> due = items.selectDue(job.getId(), odt(now), granted);
        limiter.refund(job.getId(), granted - due.size());
        if (due.isEmpty()) {
            return;
        }
        Prechecks checks = precheck(job, who, due);
        for (BatchJobItem item : due) {
            Verdict verdict = checks.verdict(item);
            if (verdict != null) {
                finishPending(job, owner, item, verdict);
                continue;
            }
            Claim claimed = claim(job, owner, item);
            if (claimed == Claim.STOP) {
                // 任务已不是 RUNNING（暂停 / 取消 / 到期）或已失去租约：本轮不再开始任何设备
                limiter.refund(job.getId(), 1);
                return;
            }
            if (claimed == Claim.CLAIMED) {
                execute(job, who, owner, item);
            }
        }
    }

    /** 预检结论：终态与原因。 */
    record Verdict(BatchItemState state, String reason) {
    }

    /**
     * 一批设备的预检结果。
     *
     * @param byId      仍存在的设备（无授权上下文，只受租户过滤）
     * @param permitted enforce 下执行身份对其有 device.command 的设备 id；shadow 为 null（不逐台检查）
     * @param payload   任务级的载荷结论（服务已删除 / 属性不可写等），null 表示载荷仍有效
     */
    record Prechecks(Map<Long, Device> byId, Set<Long> permitted, Verdict payload) {

        /** 单台设备的预检结论；可以执行为 null。 */
        Verdict verdict(BatchJobItem item) {
            Device d = item.getDeviceId() == null ? null : byId.get(item.getDeviceId());
            if (d == null) {
                return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_DELETED);
            }
            if (!Device.ENABLED.equals(d.getStatus())) {
                return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_DISABLED);
            }
            if (permitted != null && !permitted.contains(d.getId())) {
                return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_PERMISSION_REVOKED);
            }
            return payload;
        }
    }

    private Prechecks precheck(BatchJob job, BatchRunIdentity.Result who, List<BatchJobItem> due) {
        List<Long> ids = due.stream().map(BatchJobItem::getDeviceId).filter(Objects::nonNull).distinct().toList();
        Map<Long, Device> byId = ids.isEmpty() ? Map.of()
                : devices.selectBatchIds(ids).stream().collect(Collectors.toMap(Device::getId, Function.identity()));
        Set<Long> permitted = null;
        if (who.scope() != null) {
            permitted = new HashSet<>();
            if (!ids.isEmpty()) {
                AuthorizationContext.set(who.scope(), DEVICE_COMMAND);
                try {
                    for (Device d : devices.selectBatchIds(ids)) {
                        permitted.add(d.getId());
                    }
                } finally {
                    AuthorizationContext.clear();
                }
            }
        }
        return new Prechecks(byId, permitted, payloadVerdict(job));
    }

    /** 任务级载荷检查：服务仍存在、参数仍合格；属性仍可写、值仍合格。 */
    private Verdict payloadVerdict(BatchJob job) {
        JsonNode payload = job.getPayload();
        try {
            if (job.getType() == BatchJobType.INVOKE_SERVICE) {
                JsonNode service = payload.get("service");
                commands.validateParams(job.getProductKey(), service == null ? null : service.asText(),
                        payload.get("params"));
            } else {
                shadows.validateDesired(job.getProductKey(), payload.get("desired"));
            }
            return null;
        } catch (ApiException e) {
            return new Verdict(BatchItemState.FAILED, payloadReason(job.getType(), e));
        }
    }

    /** 载荷校验错误到原因码。 */
    static String payloadReason(BatchJobType type, ApiException e) {
        if (type == BatchJobType.INVOKE_SERVICE) {
            return REASON_SERVICE_NOT_FOUND.equals(e.code()) ? REASON_SERVICE_NOT_FOUND : REASON_INVALID_PARAMS;
        }
        if (e.code() != null && e.code().length() <= BatchResultTracker.MAX_REASON) {
            return e.code();
        }
        return REASON_INVALID_VALUE;
    }

    /** 预检未通过：PENDING → 终态（SKIPPED / FAILED）。 */
    private void finishPending(BatchJob job, String owner, BatchJobItem item, Verdict verdict) {
        OffsetDateTime at = odt(now());
        tx.execute(status -> {
            if (jobs.guard(job.getId(), owner, at) != 1) {
                throw new BatchLeaseLostException(job.getId());
            }
            if (items.transition(item.getId(), BatchItemState.PENDING.name(), verdict.state().name(), verdict.reason(),
                    null, at) == 1) {
                jobs.adjust(job.getId(), new BatchCounts().move(BatchItemState.PENDING, verdict.state()), at);
            }
            return null;
        });
        log.debug("Batch job {} item {} precheck: {}({})", job.getId(), item.getDeviceKey(), verdict.state(),
                verdict.reason());
    }

    /** 认领一台设备的结果。 */
    enum Claim {
        /** 已认领（PENDING → RUNNING）。 */
        CLAIMED,
        /** 该设备已不是 PENDING，跳过它继续下一台。 */
        SKIP,
        /** 任务已不是 RUNNING 或已失去租约，本轮停止开始新设备。 */
        STOP
    }

    /**
     * 认领一台设备：同一事务中先以「本实例持有租约且任务 RUNNING」锁任务行，再 PENDING → RUNNING，并调整计数。
     */
    private Claim claim(BatchJob job, String owner, BatchJobItem item) {
        OffsetDateTime at = odt(now());
        item.setStartedAt(at);
        Claim result = tx.execute(status -> {
            if (jobs.guardRunning(job.getId(), owner, at) != 1) {
                return Claim.STOP;
            }
            if (items.claim(item.getId(), at) == 1) {
                jobs.adjust(job.getId(), new BatchCounts().move(BatchItemState.PENDING, BatchItemState.RUNNING), at);
                return Claim.CLAIMED;
            }
            return Claim.SKIP;
        });
        return result == null ? Claim.STOP : result;
    }

    /**
     * 对已认领的设备调用 A1 / A2 并回写结果。调用期间设置授权上下文（enforce / read-only）。
     * 意外异常（数据库或 Redis 暂时不可用）不回滚认领：记录留在「RUNNING 无 ref_id」，超过 stale-claim 后由
     * {@link BatchRecovery} 查明是否已执行，避免在不确定时再下发一份。
     */
    private void execute(BatchJob job, BatchRunIdentity.Result who, String owner, BatchJobItem item) {
        // 带上租约 owner：A1 / A2 在写入事务里经租约栅栏确认本执行者仍持有租约（spec 5.3）
        BatchContext ctx = new BatchContext(job.getId(), who.actor(), owner);
        if (who.scope() != null) {
            AuthorizationContext.set(who.scope(), DEVICE_COMMAND);
        }
        try {
            if (job.getType() == BatchJobType.INVOKE_SERVICE) {
                invoke(job, owner, item, ctx);
            } else {
                setDesired(job, owner, item, ctx);
            }
        } catch (ApiException e) {
            AuthorizationContext.clear();
            Verdict v = rejectedByCall(job.getType(), e);
            finishRunning(job, owner, item, v);
        } catch (BatchLeaseLostException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Batch job {} item {} call failed, left for recovery: {}", job.getId(), item.getDeviceKey(),
                    e.toString());
        } finally {
            AuthorizationContext.clear();
        }
    }

    private void invoke(BatchJob job, String owner, BatchJobItem item, BatchContext ctx) {
        JsonNode payload = job.getPayload();
        IssueCommandRequest request = new IssueCommandRequest(payload.path("service").asText(), payload.get("params"));
        IssueOutcome outcome = commands.issueForBatch(ctx, item.getDeviceKey(), request);
        AuthorizationContext.clear();
        switch (outcome.kind()) {
            case ISSUED, DISPATCH_UNCERTAIN -> setRef(job, owner, item, outcome.commandId(), false);
            case OFFLINE -> retryLater(job, owner, item, REASON_DEVICE_OFFLINE);
            case TOO_MANY_PENDING -> retryLater(job, owner, item, REASON_TOO_MANY_PENDING);
        }
        log.debug("Batch job {} item {} invoked: {}", job.getId(), item.getDeviceKey(), outcome.kind());
    }

    private void setDesired(BatchJob job, String owner, BatchJobItem item, BatchContext ctx) {
        ShadowBatchOutcome outcome = shadows.patchDesiredForBatch(ctx, item.getDeviceKey(), job.getPayload().get("desired"));
        AuthorizationContext.clear();
        setRef(job, owner, item, Long.toString(outcome.version()), !outcome.online());
        log.debug("Batch job {} item {} desired written: version={} dispatch={}", job.getId(), item.getDeviceKey(),
                outcome.version(), outcome.dispatch());
    }

    /** A1 / A2 抛出的校验错误到设备终态（预检之后状态又变了，或预检之外的校验）。 */
    static Verdict rejectedByCall(BatchJobType type, ApiException e) {
        String code = e.code();
        if (BatchJobItem.REASON_DEVICE_DISABLED.equals(code)) {
            return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_DISABLED);
        }
        if (REASON_SERVICE_NOT_FOUND.equals(code)) {
            return new Verdict(BatchItemState.FAILED, REASON_SERVICE_NOT_FOUND);
        }
        if (e.status() == HttpStatus.NOT_FOUND) {
            // 设备不存在或已移出执行身份的范围（预检与调用之间发生）
            return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_DELETED);
        }
        if (type == BatchJobType.INVOKE_SERVICE) {
            return new Verdict(BatchItemState.FAILED, REASON_INVALID_PARAMS);
        }
        return new Verdict(BatchItemState.FAILED,
                code != null && code.length() <= BatchResultTracker.MAX_REASON ? code : REASON_INVALID_VALUE);
    }

    private void setRef(BatchJob job, String owner, BatchJobItem item, String ref, boolean waitingOnline) {
        OffsetDateTime at = odt(now());
        tx.execute(status -> {
            if (jobs.guard(job.getId(), owner, at) != 1) {
                // 已失去租约：记录留在「RUNNING 无 ref_id」，由下一个认领者按 batch_job_id 补回
                throw new BatchLeaseLostException(job.getId());
            }
            return items.setRef(item.getId(), ref, waitingOnline);
        });
    }

    private void retryLater(BatchJob job, String owner, BatchJobItem item, String reason) {
        OffsetDateTime at = odt(now());
        OffsetDateTime next = odt(now().plus(props.retryOffline()));
        tx.execute(status -> {
            if (jobs.guard(job.getId(), owner, at) != 1) {
                throw new BatchLeaseLostException(job.getId());
            }
            if (items.backToPending(item.getId(), reason, next) == 1) {
                jobs.adjust(job.getId(), new BatchCounts().move(BatchItemState.RUNNING, BatchItemState.PENDING), at);
            }
            return null;
        });
    }

    private void finishRunning(BatchJob job, String owner, BatchJobItem item, Verdict verdict) {
        OffsetDateTime at = odt(now());
        tx.execute(status -> {
            if (jobs.guard(job.getId(), owner, at) != 1) {
                throw new BatchLeaseLostException(job.getId());
            }
            if (items.transition(item.getId(), BatchItemState.RUNNING.name(), verdict.state().name(), verdict.reason(),
                    null, at) == 1) {
                jobs.adjust(job.getId(), new BatchCounts().move(BatchItemState.RUNNING, verdict.state()), at);
            }
            return null;
        });
        log.debug("Batch job {} item {} rejected by call: {}({})", job.getId(), item.getDeviceKey(), verdict.state(),
                verdict.reason());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }

    private static OffsetDateTime odt(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
