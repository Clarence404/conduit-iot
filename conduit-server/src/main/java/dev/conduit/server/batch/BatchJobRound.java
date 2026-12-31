package dev.conduit.server.batch;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.command.CommandDtos.IssueCommandRequest;
import dev.conduit.server.command.CommandService;
import dev.conduit.server.command.IssueOutcome;
import dev.conduit.server.credential.CredentialRotationService;
import dev.conduit.server.credential.RotationOutcome;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.gateway.DownlinkRouter;
import dev.conduit.server.ota.OtaPackage;
import dev.conduit.server.ota.OtaPackageService;
import dev.conduit.server.ota.OtaUpgradeService;
import dev.conduit.server.ota.UpgradeOutcome;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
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
 *   <li>任务级前置（{@link #taskTarget}）：UPGRADE_FIRMWARE 的固件包已删除 → PAUSED(PACKAGE_DELETED)，本轮不开始新设备
 *       （该原因的暂停不能「继续」，接口返回 409 PACKAGE_DELETED；每轮照常检查作为兜底）；</li>
 *   <li>开始新设备：数量 = min(令牌, max_in_flight − 在途, 灰度剩余)；按「从未尝试的在前、重试的按到期先后、再按 seq」取到期设备，
 *       逐台预检 →（需在线检查的类型：INVOKE_SERVICE、ROTATE_SECRET、UPGRADE_FIRMWARE）批量读在线状态，离线的只推后、不认领 →
 *       条件认领 → 调用 A1 / A2 / 轮换发起 / 升级发起 → 回写 ref_id；</li>
 *   <li>没有待执行设备且没有在途设备 → COMPLETED（之后在跟踪期内继续推进「等上线」设备）。</li>
 * </ol>
 * <p><b>预检</b>（spec 4.3，执行器自己判断原因，不靠 A1 / A2 的返回码区分；各任务类型共用）：设备不存在 → SKIPPED(DEVICE_DELETED)；
 * 已退役 → SKIPPED(DEVICE_RETIRED)；停用 → SKIPPED(DEVICE_DISABLED)；enforce 下执行身份对该设备无任务类型的目标权限点
 * （{@link BatchJobType#targetPermission()}）→ SKIPPED(PERMISSION_REVOKED)；
 * UPGRADE_FIRMWARE 设备已上报的版本等于目标版本 → SKIPPED(ALREADY_AT_VERSION)；
 * ROTATE_SECRET、UPGRADE_FIRMWARE 的设备读在线状态时经网关在线 → SKIPPED(SUB_DEVICE_VIA_GATEWAY)（V0.4-D，复用离线检查的那次读，
 * 见 {@link BatchJobType#supportsGatewayRoute()}；调用时才变成经网关的，单台逻辑返回 409 同码，同样记 SKIPPED）；
 * 服务已删除 → FAILED(SERVICE_NOT_FOUND)；属性已不可写 → FAILED(PROPERTY_NOT_WRITABLE)；ROTATE_SECRET、UPGRADE_FIRMWARE 没有设备级的载荷检查
 * （升级包是否存在在任务级检查）。
 * <p><b>令牌</b>（spec 5.4）：令牌只由真正调用了 A1 / A2 的设备消耗。预检结论（跳过 / 失败）、离线推后、A1 返回离线或
 * 未结束指令已满、调用被拒（校验错误）、认领落空都不消耗（取到后退回）。需在线检查的类型（INVOKE_SERVICE、ROTATE_SECRET、UPGRADE_FIRMWARE）每轮在令牌数之外最多多看
 * {@link #OFFLINE_SCAN_PER_ROUND} 台做离线检查（只读 Redis、不建指令记录），离线重试再多也不会占掉令牌，
 * 也不会挡住从未尝试过的设备。
 * <p><b>授权上下文</b>：enforce / read-only 下预检权限与调用 A1 / A2 / 轮换发起期间设置
 * {@code AuthorizationContext(scope, 任务类型的目标权限点)}，
 * 调用结束即清除；本类自己的任务 / 设备记录读写不在授权上下文中进行（这两张表没有范围拦截）。
 * <p><b>并发安全</b>：所有写入都以「本实例持有未过期的租约」为条件（{@link BatchJobMapper#guard}），并在同一事务中先锁任务行再改设备记录；
 * 失去租约抛 {@link BatchLeaseLostException}。本类无每任务状态（结果游标在 {@link BatchResultTracker}），可被多个执行者共用。
 * <p>日志：完成、暂停（含原因）、到期、取消收尾各一行 INFO；每台设备 DEBUG；不记载荷值。
 */
@Component
public class BatchJobRound {

    private static final Logger log = LoggerFactory.getLogger(BatchJobRound.class);

    /** 原因码：需在线检查的类型（INVOKE_SERVICE、ROTATE_SECRET、UPGRADE_FIRMWARE）设备不在线，稍后再试（到期时转 OFFLINE_UNTIL_DEADLINE）。 */
    static final String REASON_DEVICE_OFFLINE = "DEVICE_OFFLINE";
    /**
     * 需在线检查的类型（INVOKE_SERVICE、ROTATE_SECRET、UPGRADE_FIRMWARE）每轮在令牌数之外最多多取的到期设备数，用于离线检查（只读 Redis 在线状态，离线的推后重试，不消耗令牌）。
     * 每轮取 min(result-batch, 令牌 + 本值) 台：大量离线设备每轮最多被检查这么多台，在线设备不会被它们挡住。
     */
    static final int OFFLINE_SCAN_PER_ROUND = 100;
    /** 在线状态读失败的 WARN 最短间隔（毫秒）：Redis 故障期间每个任务每秒一轮，不能每轮一条。 */
    private static final long PRESENCE_WARN_INTERVAL_MILLIS = 60_000L;
    /** 原因码：该设备未结束的指令已满，稍后再试。 */
    static final String REASON_TOO_MANY_PENDING = "TOO_MANY_PENDING";
    /** 原因码：服务已从物模型删除。 */
    static final String REASON_SERVICE_NOT_FOUND = "SERVICE_NOT_FOUND";
    /** 原因码：服务参数按当前物模型不合格。 */
    static final String REASON_INVALID_PARAMS = "INVALID_PARAMS";
    /** 原因码：属性已不可写。 */
    static final String REASON_PROPERTY_NOT_WRITABLE = "PROPERTY_NOT_WRITABLE";
    /** 错误码：UPGRADE_FIRMWARE 调用时固件包已不存在（预检之后被删除）。 */
    static final String REASON_PACKAGE_NOT_FOUND = "PACKAGE_NOT_FOUND";
    /** 原因码：期望值按当前物模型不合格（无更具体的码时）。 */
    static final String REASON_INVALID_VALUE = "INVALID_VALUE";

    /**
     * 按码分支时只认的错误码（国际化 A 冻结，plan 裁定 8）：基线 {@code dfdb580} 中批量任务调用路径上已经带码的异常的码。
     * 国际化 A 给原本无码的异常补了码（如 {@code INVALID_DESIRED}、{@code INVALID_PARAMS}、{@code SERVICE_REQUIRED}、
     * {@code PRODUCT_NOT_FOUND}、{@code DEVICE_NOT_FOUND}）；若按「有无码」分支，这些新码会改变设备明细原因与创建接口的
     * {@code INVALID_PAYLOAD}。集合之外的码一律按基线的「无码」处理。逐个核对来源（基线代码）：
     * <ul>
     *   <li>{@code command/CommandService}：SERVICE_NOT_FOUND、DEVICE_RETIRED、DEVICE_DISABLED、DEVICE_OFFLINE、
     *       TOO_MANY_PENDING、COMMAND_DISPATCH_UNCERTAIN（{@code CommandParamValidator} 无码）；</li>
     *   <li>{@code shadow/ShadowService}：TOO_MANY_PROPERTIES、PROPERTY_NOT_WRITABLE、SHADOW_TOO_LARGE、
     *       SHADOW_VERSION_CONFLICT、SHADOW_EMPTY、DEVICE_RETIRED、DEVICE_DISABLED；</li>
     *   <li>{@code credential/CredentialRotationService}：DEVICE_OFFLINE、CREDENTIAL_DISPATCH_FAILED、
     *       SUB_DEVICE_VIA_GATEWAY、ROTATION_STATE_CONFLICT、DEVICE_RETIRED、DEVICE_DISABLED；</li>
     *   <li>{@code ota/OtaUpgradeService}（含 {@code OtaPackageService.packageNotFound}）：DEVICE_OFFLINE、ALREADY_AT_VERSION、
     *       OTA_DISPATCH_FAILED、INVALID_REQUEST、OTA_NOT_CONFIGURED、SUB_DEVICE_VIA_GATEWAY、PACKAGE_NOT_FOUND、
     *       UPGRADE_STATE_CONFLICT、DEVICE_RETIRED、DEVICE_DISABLED；</li>
     *   <li>{@code batch/BatchRequestReader} 与 {@code BatchJobService.normalizePayload}：INVALID_REQUEST、UNKNOWN_FIELD、
     *       INVALID_PAYLOAD、PACKAGE_NOT_FOUND。</li>
     * </ul>
     * 基线无码：{@code DeviceService.require}、{@code ProductService.require}、各服务的「产品不存在」「设备不存在」与参数 /
     * 期望值的逐项校验。<b>不得向本集合添加码</b>：新码要进入明细原因须另行设计并改明细的前端映射。
     */
    static final Set<String> LEGACY_REASON_CODES = Set.of(
            "SERVICE_NOT_FOUND", "DEVICE_RETIRED", "DEVICE_DISABLED", "DEVICE_OFFLINE", "TOO_MANY_PENDING",
            "COMMAND_DISPATCH_UNCERTAIN", "TOO_MANY_PROPERTIES", "PROPERTY_NOT_WRITABLE", "SHADOW_TOO_LARGE",
            "SHADOW_VERSION_CONFLICT", "SHADOW_EMPTY", "CREDENTIAL_DISPATCH_FAILED", "SUB_DEVICE_VIA_GATEWAY",
            "DEVICE_HTTP_ONLY",
            "ROTATION_STATE_CONFLICT", "ALREADY_AT_VERSION", "OTA_DISPATCH_FAILED", "INVALID_REQUEST",
            "OTA_NOT_CONFIGURED", "PACKAGE_NOT_FOUND", "UPGRADE_STATE_CONFLICT", "UNKNOWN_FIELD", "INVALID_PAYLOAD");

    /**
     * 按码分支用的码：在 {@link #LEGACY_REASON_CODES} 中才返回，否则返回 null。
     * <p>国际化 A 之后每个异常都带码；返回 null 的分支等同于基线 dfdb580 中「无码异常」的分支，明细原因因此与基线一致
     * （{@code BatchJobRoundTest.payloadReasonUnchangedForNewlyCodedErrors} 以基线函数体逐一对照）。
     */
    static String legacyCode(ApiException e) {
        String code = e.code();
        return LEGACY_REASON_CODES.contains(code) ? code : null;
    }

    private final BatchJobMapper jobs;
    private final BatchJobItemMapper items;
    private final DeviceMapper devices;
    private final CommandService commands;
    private final ShadowService shadows;
    private final CredentialRotationService rotations;
    private final OtaUpgradeService upgrades;
    private final OtaPackageService packages;
    private final PresenceStore presence;
    private final BatchRunIdentity identity;
    private final BatchResultTracker tracker;
    private final BatchRecovery recovery;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final BatchProperties props;
    /** 上次记「在线状态读失败」WARN 的时刻（毫秒）。 */
    private final AtomicLong lastPresenceWarn = new AtomicLong();

    public BatchJobRound(BatchJobMapper jobs, BatchJobItemMapper items, DeviceMapper devices, CommandService commands,
                         ShadowService shadows, CredentialRotationService rotations, OtaUpgradeService upgrades,
                         OtaPackageService packages, PresenceStore presence, BatchRunIdentity identity,
                         BatchResultTracker tracker, BatchRecovery recovery, TransactionTemplate tx, Clock clock,
                         BatchProperties props) {
        this.jobs = jobs;
        this.items = items;
        this.devices = devices;
        this.commands = commands;
        this.shadows = shadows;
        this.rotations = rotations;
        this.upgrades = upgrades;
        this.packages = packages;
        this.presence = presence;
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
        // 8. 任务级前置：升级包已删除 → 暂停，本轮不开始新设备
        TaskTarget target = taskTarget(job);
        if (target.packageDeleted()) {
            pause(job, owner, now, PauseReason.PACKAGE_DELETED, "firmware package deleted");
            return keep(reload(jobId));
        }
        // 9. 开始新设备
        startDevices(job, who, owner, now, inFlight, limiter, target.version());
        // 10. 完成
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
        boolean rewritable = job.getType().rewritesUnknown()
                && items.countRewritable(job.getId(), job.getType().rewritableUnknownReason()) > 0;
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
     * 失败率是否超过阈值。样本见 {@link BatchJobDtos.ThresholdSample#of}（只看上次「继续」之后新结束的设备，跳过不计）；
     * 样本少于 {@code min_samples_for_threshold} 不判；失败率 = 失败 / 样本，「超过」为严格大于。
     */
    static boolean thresholdExceeded(BatchJob job) {
        BatchJobDtos.ThresholdSample sample = BatchJobDtos.ThresholdSample.of(job);
        if (sample.finished() < Math.max(nz(job.getMinSamplesForThreshold()), 1) || sample.failed() <= 0) {
            return false;
        }
        return (long) sample.failed() * 100 > (long) nz(job.getFailureThreshold()) * sample.finished();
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

    /**
     * 任务级前置检查的结果。
     *
     * @param packageDeleted UPGRADE_FIRMWARE 的固件包已删除（或已不属于任务产品），任务须暂停
     * @param version        UPGRADE_FIRMWARE 的目标版本（用于逐台预检 ALREADY_AT_VERSION）；其他类型为 null
     */
    record TaskTarget(boolean packageDeleted, String version) {
    }

    /** 任务级前置检查：UPGRADE_FIRMWARE 每轮查包（在任务的租户上下文中），其余类型没有。 */
    private TaskTarget taskTarget(BatchJob job) {
        return switch (job.getType()) {
            case SET_DESIRED, INVOKE_SERVICE, ROTATE_SECRET -> new TaskTarget(false, null);
            case UPGRADE_FIRMWARE -> {
                Long packageId = BatchJobService.packageId(job);
                Optional<OtaPackage> pkg = packageId == null ? Optional.empty()
                        : packages.findForProduct(job.getProductId(), packageId);
                yield pkg.map(p -> new TaskTarget(false, p.getVersion())).orElseGet(() -> new TaskTarget(true, null));
            }
        };
    }

    /**
     * 第 9 步：按配额取到期的待执行设备，逐台预检、（需在线检查的类型）检查在线、认领、调用。
     * <ol>
     *   <li>先取 min(配额, 可用令牌) 个令牌；取不到就不开始任何设备（离线检查也不做）；</li>
     *   <li>取到期设备 min(result-batch, 令牌 + {@link #OFFLINE_SCAN_PER_ROUND}) 台（SET_DESIRED 只取令牌数），顺序见
     *       {@link BatchJobItemMapper#selectDue}；</li>
     *   <li>按顺序处理：预检未通过的直接结束；需在线检查的类型中按 Redis 不在线的收集起来，最后在一个事务里推后 retry-offline
     *       （仍为 PENDING，计数不变，不建指令）；其余认领并调用；</li>
     *   <li>本轮「开始」名额 = 取到的令牌数：预检结束与认领各占一个（灰度首批台数与每轮上限因此不变），离线推后不占；名额用完后
     *       剩下的设备留在 PENDING，下一轮再取（离线的照样推后）；</li>
     *   <li>令牌只由真正调用了 A1 / A2 的设备消耗（{@link #execute} 返回 true），其余全部退回。</li>
     * </ol>
     * 在线状态读失败时本轮不开始需在线检查类型的设备（令牌全部退回），WARN 每分钟最多一条。
     */
    private void startDevices(BatchJob job, BatchRunIdentity.Result who, String owner, Instant now, int inFlight,
                              BatchRateLimiter limiter, String targetVersion) {
        int quota = startQuota(job, inFlight, props.resultBatch());
        if (quota <= 0) {
            return;
        }
        int granted = limiter.acquire(job.getId(), quota, now.toEpochMilli());
        if (granted <= 0) {
            return;
        }
        int used = 0;
        try {
            boolean invoke = job.getType().needsOnlineCheck();
            int scan = invoke ? Math.max(granted, Math.min(props.resultBatch(), granted + OFFLINE_SCAN_PER_ROUND))
                    : granted;
            List<BatchJobItem> due = items.selectDue(job.getId(), odt(now), scan);
            if (due.isEmpty()) {
                return;
            }
            Prechecks checks = precheck(job, who, due, targetVersion);
            Map<String, Presence> online = null;
            if (invoke) {
                List<BatchJobItem> candidates = due.stream().filter(i -> checks.verdict(i) == null).toList();
                if (!candidates.isEmpty()) {
                    online = onlineKeys(job, candidates);
                    if (online == null) {
                        return;
                    }
                }
            }
            // 本轮「开始」名额 = 令牌数：预检结束与认领都占名额（灰度首批台数与每轮上限据此不变），离线推后不占
            int slots = granted;
            List<Long> offline = new ArrayList<>();
            for (BatchJobItem item : due) {
                Verdict verdict = checks.verdict(item);
                if (verdict != null) {
                    if (slots > 0) {
                        finishPending(job, owner, item, verdict);
                        slots--;
                    }
                    continue;
                }
                if (online != null && !online.containsKey(item.getDeviceKey())) {
                    offline.add(item.getId());
                    continue;
                }
                if (online != null && online.get(item.getDeviceKey()).connectionless()) {
                    // 只用 HTTP 上报的设备没有连接，等多久都发不下去：直接结束，占一个名额、不耗令牌
                    if (slots > 0) {
                        finishPending(job, owner, item,
                                new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_HTTP_ONLY));
                        slots--;
                    }
                    continue;
                }
                if (online != null && !job.getType().supportsGatewayRoute()
                        && DownlinkRouter.onlineViaGateway(Optional.ofNullable(online.get(item.getDeviceKey())))) {
                    // 经网关在线的子设备不支持轮换密钥 / 升级固件：与预检结论一样直接结束，占一个名额、不耗令牌
                    if (slots > 0) {
                        finishPending(job, owner, item,
                                new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_SUB_DEVICE_VIA_GATEWAY));
                        slots--;
                    }
                    continue;
                }
                if (slots <= 0) {
                    continue;
                }
                Claim claimed = claim(job, owner, item);
                if (claimed == Claim.STOP) {
                    // 任务已不是 RUNNING（暂停 / 取消 / 到期）或已失去租约：本轮不再开始任何设备（离线的下一轮再查）
                    return;
                }
                if (claimed == Claim.CLAIMED) {
                    slots--;
                    if (execute(job, who, owner, item)) {
                        used++;
                    }
                }
            }
            deferOffline(job, owner, offline);
        } finally {
            limiter.refund(job.getId(), granted - used);
        }
    }

    /**
     * 批量读在线状态（一次 Redis 管道），返回在线设备的 deviceKey → 在线状态（含来源 via，供经网关检查）；
     * 口径与 A1 相同（有记录且 online）。读失败返回 null。
     */
    private Map<String, Presence> onlineKeys(BatchJob job, List<BatchJobItem> candidates) {
        try {
            Map<String, Presence> states = presence.getAll(candidates.stream().map(BatchJobItem::getDeviceKey)
                    .distinct().toList());
            Map<String, Presence> online = new HashMap<>();
            states.forEach((k, p) -> {
                if (p.online()) {
                    online.put(k, p);
                }
            });
            return online;
        } catch (RuntimeException e) {
            long nowMillis = clock.millis();
            long last = lastPresenceWarn.get();
            if (nowMillis - last >= PRESENCE_WARN_INTERVAL_MILLIS && lastPresenceWarn.compareAndSet(last, nowMillis)) {
                log.warn("Batch job {} presence unavailable, not starting devices this round: {}", job.getId(),
                        e.toString());
            } else {
                log.debug("Batch job {} presence unavailable: {}", job.getId(), e.toString());
            }
            return null;
        }
    }

    /**
     * 离线设备推后重试（spec 5.4「离线重试只查 Redis 在线状态，不建指令记录」）：仍为 PENDING，原因记 DEVICE_OFFLINE，
     * next_attempt_at = 现在 + retry-offline。状态与计数都不变；仍以租约为条件（同一事务先锁任务行）。
     */
    private void deferOffline(BatchJob job, String owner, List<Long> itemIds) {
        if (itemIds.isEmpty()) {
            return;
        }
        OffsetDateTime at = odt(now());
        OffsetDateTime next = odt(now().plus(props.retryOffline()));
        Integer n = tx.execute(status -> {
            if (jobs.guard(job.getId(), owner, at) != 1) {
                throw new BatchLeaseLostException(job.getId());
            }
            return items.deferPending(job.getId(), itemIds, REASON_DEVICE_OFFLINE, next);
        });
        log.debug("Batch job {} deferred {} offline devices", job.getId(), n);
    }

    /** 预检结论：终态与原因。 */
    record Verdict(BatchItemState state, String reason) {
    }

    /**
     * 一批设备的预检结果。
     *
     * @param byId      仍存在的设备（无授权上下文，只受租户过滤）
     * @param permitted     enforce 下执行身份对其有任务类型目标权限点的设备 id；shadow 为 null（不逐台检查）
     * @param payload       任务级的载荷结论（服务已删除 / 属性不可写等），null 表示载荷仍有效
     * @param targetVersion UPGRADE_FIRMWARE 的目标版本：设备已上报的版本等于它时跳过；其他类型为 null
     */
    record Prechecks(Map<Long, Device> byId, Set<Long> permitted, Verdict payload, String targetVersion) {

        /** 单台设备的预检结论；可以执行为 null。 */
        Verdict verdict(BatchJobItem item) {
            Device d = item.getDeviceId() == null ? null : byId.get(item.getDeviceId());
            if (d == null) {
                return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_DELETED);
            }
            if (Device.RETIRED.equals(d.getStatus())) {
                return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_RETIRED);
            }
            if (!Device.ENABLED.equals(d.getStatus())) {
                return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_DISABLED);
            }
            if (permitted != null && !permitted.contains(d.getId())) {
                return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_PERMISSION_REVOKED);
            }
            if (targetVersion != null && targetVersion.equals(d.getFirmwareVersion())) {
                return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_ALREADY_AT_VERSION);
            }
            return payload;
        }
    }

    private Prechecks precheck(BatchJob job, BatchRunIdentity.Result who, List<BatchJobItem> due, String targetVersion) {
        List<Long> ids = due.stream().map(BatchJobItem::getDeviceId).filter(Objects::nonNull).distinct().toList();
        Map<Long, Device> byId = ids.isEmpty() ? Map.of()
                : devices.selectBatchIds(ids).stream().collect(Collectors.toMap(Device::getId, Function.identity()));
        Set<Long> permitted = null;
        if (who.scope() != null) {
            permitted = new HashSet<>();
            if (!ids.isEmpty()) {
                AuthorizationContext.set(who.scope(), job.getType().targetPermission());
                try {
                    for (Device d : devices.selectBatchIds(ids)) {
                        permitted.add(d.getId());
                    }
                } finally {
                    AuthorizationContext.clear();
                }
            }
        }
        return new Prechecks(byId, permitted, payloadVerdict(job), targetVersion);
    }

    /** 任务级载荷检查：服务仍存在、参数仍合格；属性仍可写、值仍合格。 */
    private Verdict payloadVerdict(BatchJob job) {
        JsonNode payload = job.getPayload();
        try {
            switch (job.getType()) {
                case INVOKE_SERVICE -> {
                    JsonNode service = payload.get("service");
                    commands.validateParams(job.getProductKey(), service == null ? null : service.asText(),
                            payload.get("params"));
                }
                case SET_DESIRED -> shadows.validateDesired(job.getProductKey(), payload.get("desired"));
                case ROTATE_SECRET -> {
                    // 没有任务级载荷：恒为通过
                }
                case UPGRADE_FIRMWARE -> {
                    // 包是否存在在任务级检查（taskTarget），已删除时整个任务暂停，不逐台记失败
                }
            }
            return null;
        } catch (ApiException e) {
            return new Verdict(BatchItemState.FAILED, payloadReason(job.getType(), e));
        }
    }

    /** 载荷校验错误到原因码；只认 {@link #LEGACY_REASON_CODES} 中的码。 */
    static String payloadReason(BatchJobType type, ApiException e) {
        return switch (type) {
            case INVOKE_SERVICE -> REASON_SERVICE_NOT_FOUND.equals(legacyCode(e)) ? REASON_SERVICE_NOT_FOUND
                    : REASON_INVALID_PARAMS;
            case SET_DESIRED, ROTATE_SECRET, UPGRADE_FIRMWARE -> {
                String code = legacyCode(e);
                yield code != null && code.length() <= BatchResultTracker.MAX_REASON ? code : REASON_INVALID_VALUE;
            }
        };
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
     *
     * @return 是否消耗令牌：建了指令 / 写了期望值，或结果不确定（意外异常）时为 true；A1 返回离线 / 未结束指令已满、
     *         调用被拒（校验错误）时为 false
     */
    private boolean execute(BatchJob job, BatchRunIdentity.Result who, String owner, BatchJobItem item) {
        // 带上租约 owner：A1 / A2 在写入事务里经租约栅栏确认本执行者仍持有租约（spec 5.3）
        BatchContext ctx = new BatchContext(job.getId(), who.actor(), owner);
        if (who.scope() != null) {
            AuthorizationContext.set(who.scope(), job.getType().targetPermission());
        }
        try {
            return switch (job.getType()) {
                case INVOKE_SERVICE -> invoke(job, owner, item, ctx);
                case SET_DESIRED -> {
                    setDesired(job, owner, item, ctx);
                    yield true;
                }
                case ROTATE_SECRET -> rotate(job, owner, item, ctx);
                case UPGRADE_FIRMWARE -> upgrade(job, owner, item, ctx);
            };
        } catch (ApiException e) {
            AuthorizationContext.clear();
            if (REASON_PACKAGE_NOT_FOUND.equals(legacyCode(e))) {
                // 固件包在预检与调用之间被删除：不算这台设备的结果，退回待执行，下一轮任务级检查暂停任务
                retryLater(job, owner, item, null, null);
                return false;
            }
            Verdict v = rejectedByCall(job.getType(), e);
            finishRunning(job, owner, item, v);
            return false;
        } catch (BatchLeaseLostException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Batch job {} item {} call failed, left for recovery: {}", job.getId(), item.getDeviceKey(),
                    e.toString());
            return true;
        } finally {
            AuthorizationContext.clear();
        }
    }

    /** 调用 A1；返回是否建了指令（离线 / 未结束指令已满时未建，稍后再试、不耗令牌）。 */
    private boolean invoke(BatchJob job, String owner, BatchJobItem item, BatchContext ctx) {
        JsonNode payload = job.getPayload();
        IssueCommandRequest request = new IssueCommandRequest(payload.path("service").asText(), payload.get("params"));
        IssueOutcome outcome = commands.issueForBatch(ctx, item.getDeviceKey(), request);
        AuthorizationContext.clear();
        log.debug("Batch job {} item {} invoked: {}", job.getId(), item.getDeviceKey(), outcome.kind());
        switch (outcome.kind()) {
            case ISSUED, DISPATCH_UNCERTAIN -> {
                setRef(job, owner, item, outcome.commandId(), false);
                return true;
            }
            case OFFLINE -> retryLater(job, owner, item, REASON_DEVICE_OFFLINE);
            case TOO_MANY_PENDING -> retryLater(job, owner, item, REASON_TOO_MANY_PENDING);
        }
        return false;
    }

    /**
     * 调用在线轮换发起；返回是否消耗令牌。ISSUED 记轮换 id 为 ref_id（耗令牌）；OFFLINE 推后 retry-offline（退还令牌）；
     * DISPATCH_FAILED（轮换已建但已作废）记 FAILED(DISPATCH_FAILED)（耗令牌）。轮换有效期上限为任务跟踪截止时刻。
     */
    private boolean rotate(BatchJob job, String owner, BatchJobItem item, BatchContext ctx) {
        RotationOutcome outcome = rotations.issueForBatch(ctx, item.getDeviceKey(), job.getTrackingUntil().toInstant());
        AuthorizationContext.clear();
        log.debug("Batch job {} item {} rotation issued: {}", job.getId(), item.getDeviceKey(), outcome.kind());
        switch (outcome.kind()) {
            case ISSUED -> setRef(job, owner, item, outcome.rotationId(), false);
            case OFFLINE -> {
                retryLater(job, owner, item, REASON_DEVICE_OFFLINE);
                return false;
            }
            case DISPATCH_FAILED -> finishRunning(job, owner, item,
                    new Verdict(BatchItemState.FAILED, BatchJobItem.REASON_DISPATCH_FAILED));
        }
        return true;
    }

    /**
     * 调用单台升级发起（spec 5）；返回是否消耗令牌。ISSUED 记升级 id 为 ref_id（耗令牌）；OFFLINE 推后 retry-offline（退还令牌）；
     * ALREADY_AT_VERSION（预检之后设备刚上报了目标版本）记 SKIPPED(ALREADY_AT_VERSION)（退还令牌）；DISPATCH_FAILED（升级已建但已作废）
     * 记 FAILED(DISPATCH_FAILED)（耗令牌）。升级有效期取 min(timeoutMinutes, 任务跟踪截止)。
     */
    private boolean upgrade(BatchJob job, String owner, BatchJobItem item, BatchContext ctx) {
        JsonNode payload = job.getPayload();
        UpgradeOutcome outcome = upgrades.issueForBatch(ctx, item.getDeviceKey(), payload.path("packageId").asLong(),
                payload.path("timeoutMinutes").asInt(OtaUpgradeService.DEFAULT_TIMEOUT_MINUTES),
                job.getTrackingUntil().toInstant());
        AuthorizationContext.clear();
        log.debug("Batch job {} item {} upgrade issued: {}", job.getId(), item.getDeviceKey(), outcome.kind());
        return switch (outcome.kind()) {
            case ISSUED -> {
                setRef(job, owner, item, outcome.upgradeId(), false);
                yield true;
            }
            case OFFLINE -> {
                retryLater(job, owner, item, REASON_DEVICE_OFFLINE);
                yield false;
            }
            case ALREADY_AT_VERSION -> {
                finishRunning(job, owner, item,
                        new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_ALREADY_AT_VERSION));
                yield false;
            }
            case DISPATCH_FAILED -> {
                finishRunning(job, owner, item,
                        new Verdict(BatchItemState.FAILED, BatchJobItem.REASON_DISPATCH_FAILED));
                yield true;
            }
        };
    }

    private void setDesired(BatchJob job, String owner, BatchJobItem item, BatchContext ctx) {
        ShadowBatchOutcome outcome = shadows.patchDesiredForBatch(ctx, item.getDeviceKey(), job.getPayload().get("desired"));
        AuthorizationContext.clear();
        setRef(job, owner, item, Long.toString(outcome.version()), !outcome.online());
        log.debug("Batch job {} item {} desired written: version={} dispatch={}", job.getId(), item.getDeviceKey(),
                outcome.version(), outcome.dispatch());
    }

    /**
     * A1 / A2 抛出的校验错误到设备终态（预检之后状态又变了，或预检之外的校验）。只认 {@link #LEGACY_REASON_CODES} 中的码。
     */
    static Verdict rejectedByCall(BatchJobType type, ApiException e) {
        String code = legacyCode(e);
        if (BatchJobItem.REASON_DEVICE_DISABLED.equals(code)) {
            return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_DISABLED);
        }
        if (BatchJobItem.REASON_DEVICE_RETIRED.equals(code)) {
            return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_RETIRED);
        }
        if (BatchJobItem.REASON_SUB_DEVICE_VIA_GATEWAY.equals(code)) {
            // 预检之后设备改为经网关在线：轮换 / 升级的单台逻辑返回 409 同码
            return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_SUB_DEVICE_VIA_GATEWAY);
        }
        if (BatchJobItem.REASON_DEVICE_HTTP_ONLY.equals(code)) {
            return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_HTTP_ONLY);
        }
        if (REASON_SERVICE_NOT_FOUND.equals(code)) {
            return new Verdict(BatchItemState.FAILED, REASON_SERVICE_NOT_FOUND);
        }
        if (e.status() == HttpStatus.NOT_FOUND) {
            // 设备不存在或已移出执行身份的范围（预检与调用之间发生）
            return new Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_DELETED);
        }
        return switch (type) {
            case INVOKE_SERVICE -> new Verdict(BatchItemState.FAILED, REASON_INVALID_PARAMS);
            case SET_DESIRED, ROTATE_SECRET, UPGRADE_FIRMWARE -> new Verdict(BatchItemState.FAILED,
                    code != null && code.length() <= BatchResultTracker.MAX_REASON ? code : REASON_INVALID_VALUE);
        };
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
        retryLater(job, owner, item, reason, odt(now().plus(props.retryOffline())));
    }

    /**
     * RUNNING（无 ref_id）→ PENDING，记重试原因与下次尝试时刻（null = 立即可再试），计数相应调整；以租约为条件。
     */
    private void retryLater(BatchJob job, String owner, BatchJobItem item, String reason, OffsetDateTime next) {
        OffsetDateTime at = odt(now());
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
