package dev.conduit.server.batch;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.AuthorizedScope;
import dev.conduit.server.command.CommandService;
import dev.conduit.server.command.IssueOutcome;
import dev.conduit.server.credential.CredentialRotationService;
import dev.conduit.server.credential.RotationOutcome;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.ota.OtaPackage;
import dev.conduit.server.ota.OtaPackageService;
import dev.conduit.server.ota.OtaUpgradeService;
import dev.conduit.server.ota.UpgradeOutcome;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.shadow.ShadowService;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link BatchJobRound}（spec 5.2）：失败率只计「继续」之后的样本且样本不足不判、灰度首批结束（含等上线）暂停、在途上限与灰度配额、
 * 到截止时间转 EXPIRED（含暂停中的任务）、执行身份失权转 PAUSED(PERMISSION)、失去租约即停、调用错误码到设备终态的映射；
 * 令牌只给真正调用 A1 的设备（离线检查推后、A1 返回离线 / 指令已满、在线状态读失败都不耗令牌，终审 C1）；
 * 继续之后只有 UNKNOWN 被改写时不再暂停（终审 I1）。
 */
class BatchJobRoundTest {

    private static final Instant NOW = Instant.parse("2026-12-03T08:00:00Z");

    private BatchJobMapper jobs;
    private BatchJobItemMapper items;
    private BatchRunIdentity identity;
    private BatchResultTracker tracker;
    private DeviceMapper devices;
    private CommandService commands;
    private PresenceStore presence;
    private CredentialRotationService rotations;
    private OtaUpgradeService upgrades;
    private OtaPackageService packages;
    private BatchJobRound round;
    private BatchJob current;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        jobs = mock(BatchJobMapper.class);
        items = mock(BatchJobItemMapper.class);
        identity = mock(BatchRunIdentity.class);
        tracker = mock(BatchResultTracker.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        devices = mock(DeviceMapper.class);
        commands = mock(CommandService.class);
        presence = mock(PresenceStore.class);
        rotations = mock(CredentialRotationService.class);
        upgrades = mock(OtaUpgradeService.class);
        packages = mock(OtaPackageService.class);
        OtaPackage pkg = new OtaPackage();
        pkg.setId(11L);
        pkg.setProductId(5L);
        pkg.setVersion("1.2.0");
        when(packages.findForProduct(5L, 11L)).thenReturn(java.util.Optional.of(pkg));
        round = new BatchJobRound(jobs, items, devices, commands, mock(ShadowService.class), rotations, upgrades,
                packages, presence, identity, tracker, mock(BatchRecovery.class), tx, Clock.fixed(NOW, ZoneOffset.UTC), BatchProperties.defaults());
        when(jobs.selectById(anyLong())).thenAnswer(inv -> current);
        when(jobs.guard(anyLong(), anyString(), any())).thenReturn(1);
        when(identity.check(any())).thenReturn(new BatchRunIdentity.Result(new AuthPrincipal(7L, 1L, "ops", "TENANT_ADMIN"),
                null, null));
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    private static OffsetDateTime at(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    /** 运行中的任务：100 台全部待执行，本实例持有租约，截止时间在 1 小时后。 */
    private static BatchJob job() {
        BatchJob j = new BatchJob();
        j.setId(9L);
        j.setTenantId(1L);
        j.setType(BatchJobType.INVOKE_SERVICE);
        j.setState(BatchJobState.RUNNING);
        j.setRate(10);
        j.setMaxInFlight(100);
        j.setCanarySize(0);
        j.setFailureThreshold(20);
        j.setMinSamplesForThreshold(10);
        j.setTotal(100);
        j.setPendingCount(100);
        j.setRunningCount(0);
        j.setSucceededCount(0);
        j.setFailedCount(0);
        j.setSkippedCount(0);
        j.setUnknownCount(0);
        j.setThresholdBaseSucceeded(0);
        j.setThresholdBaseFailed(0);
        j.setThresholdBaseUnknown(0);
        j.setDeadline(at(NOW.plusSeconds(3600)));
        j.setTrackingUntil(at(NOW.plusSeconds(4200)));
        j.setLeaseOwner("me");
        j.setLeaseUntil(at(NOW.plusSeconds(30)));
        return j;
    }

    private static BatchJob finished(int succeeded, int failed, int unknown, int skipped) {
        BatchJob j = job();
        j.setSucceededCount(succeeded);
        j.setFailedCount(failed);
        j.setUnknownCount(unknown);
        j.setSkippedCount(skipped);
        j.setPendingCount(100 - succeeded - failed - unknown - skipped);
        return j;
    }

    @Test
    void failureRateNeedsEnoughSamplesAndExcludesSkipped() {
        // 9 个样本全部失败：样本不足，不判
        assertThat(BatchJobRound.thresholdExceeded(finished(0, 9, 0, 50))).isFalse();
        // 10 个样本 2 个失败 = 20 %，不超过
        assertThat(BatchJobRound.thresholdExceeded(finished(8, 2, 0, 0))).isFalse();
        // 10 个样本 3 个失败 = 30 %
        assertThat(BatchJobRound.thresholdExceeded(finished(7, 3, 0, 0))).isTrue();
        // 结果未知计入分母
        assertThat(BatchJobRound.thresholdExceeded(finished(5, 3, 7, 0))).isFalse();
        // 阈值 0：样本足够且有任何失败即暂停
        BatchJob zero = finished(10, 1, 0, 0);
        zero.setFailureThreshold(0);
        assertThat(BatchJobRound.thresholdExceeded(zero)).isTrue();
    }

    @Test
    void failureRateOnlyCountsDevicesFinishedAfterResume() {
        BatchJob j = finished(7, 5, 0, 0);
        assertThat(BatchJobRound.thresholdExceeded(j)).isTrue();
        // 继续时以当时计数为基线：之后 4 个新样本，不足 10，不判
        j.setThresholdBaseSucceeded(7);
        j.setThresholdBaseFailed(5);
        j.setSucceededCount(10);
        j.setFailedCount(6);
        assertThat(BatchJobRound.thresholdExceeded(j)).isFalse();
        // 新样本 11 个、失败 1 个：不超过
        j.setSucceededCount(17);
        assertThat(BatchJobRound.thresholdExceeded(j)).isFalse();
        // 新样本 12 个、失败 4 个（33 %）
        j.setSucceededCount(15);
        j.setFailedCount(9);
        assertThat(BatchJobRound.thresholdExceeded(j)).isTrue();
    }

    @Test
    void canaryPausesWhenFirstBatchIsDoneOrWaitingOnline() {
        BatchJob j = job();
        j.setCanarySize(10);
        // 已开始 10 台，其中 2 台仍在途：不暂停
        j.setPendingCount(90);
        assertThat(BatchJobRound.canaryReached(j, 2)).isFalse();
        // 其余都已结束或等上线（不计在途）：暂停
        assertThat(BatchJobRound.canaryReached(j, 0)).isTrue();
        // 只开始了 6 台：继续开始
        j.setPendingCount(94);
        assertThat(BatchJobRound.canaryReached(j, 0)).isFalse();
        assertThat(BatchJobRound.startQuota(j, 0, 500)).isEqualTo(4);
        // 人工继续后不再有灰度暂停，配额只受在途上限限制
        j.setPendingCount(90);
        j.setResumedAt(at(NOW));
        assertThat(BatchJobRound.canaryReached(j, 0)).isFalse();
        assertThat(BatchJobRound.startQuota(j, 0, 500)).isEqualTo(100);
        // 全部设备都在首批内：不暂停（直接完成）
        BatchJob small = job();
        small.setCanarySize(200);
        small.setPendingCount(0);
        assertThat(BatchJobRound.canaryReached(small, 0)).isFalse();
    }

    @Test
    void inFlightLimitCapsNewStarts() {
        BatchJob j = job();
        j.setMaxInFlight(5);
        assertThat(BatchJobRound.startQuota(j, 3, 500)).isEqualTo(2);
        assertThat(BatchJobRound.startQuota(j, 5, 500)).isZero();
        assertThat(BatchJobRound.startQuota(j, 9, 500)).isZero();
        j.setMaxInFlight(1000);
        assertThat(BatchJobRound.startQuota(j, 0, 500)).isEqualTo(500);
    }

    @Test
    void inFlightFullStartsNothing() {
        current = job();
        current.setMaxInFlight(3);
        when(items.countInFlight(9L)).thenReturn(3);
        BatchRateLimiter limiter = new BatchRateLimiter(50);
        limiter.allocate(List.of(new BatchRateLimiter.Demand(9L, 1L, 10)), NOW.toEpochMilli());

        assertThat(round.run(9L, 1L, "me", limiter).disposition()).isEqualTo(BatchJobRound.Disposition.KEEP);
        verify(items, never()).selectDue(anyLong(), any(), anyInt());
        // 令牌未被消耗
        assertThat(limiter.acquire(9L, 100, NOW.toEpochMilli())).isEqualTo(10);
    }

    @Test
    void pausedJobPastDeadlineExpires() {
        current = job();
        current.setState(BatchJobState.PAUSED);
        current.setPauseReason(PauseReason.MANUAL);
        current.setDeadline(at(NOW.minusSeconds(1)));
        when(jobs.expireByOwner(eq(9L), eq("me"), any())).thenAnswer(inv -> {
            current.setState(BatchJobState.EXPIRED);
            current.setPendingCount(0);
            current.setSkippedCount(100);
            return 1;
        });
        when(items.skipPendingOffline(eq(9L), any())).thenReturn(3);
        when(items.skipPending(eq(9L), eq("DEADLINE"), any())).thenReturn(97);

        round.run(9L, 1L, "me", new BatchRateLimiter(50));

        verify(jobs).expireByOwner(eq(9L), eq("me"), any());
        verify(jobs).movePendingToSkipped(eq(9L), eq(100), any());
        verify(identity, never()).check(any());
    }

    @Test
    void revokedRunAsIdentityPausesWithPermission() {
        current = job();
        when(identity.check(any())).thenReturn(new BatchRunIdentity.Result(null, null, "run-as user missing or disabled"));
        when(jobs.pauseByOwner(eq(9L), eq("me"), eq("PERMISSION"), any())).thenReturn(1);

        round.run(9L, 1L, "me", new BatchRateLimiter(50));

        verify(jobs).pauseByOwner(eq(9L), eq("me"), eq("PERMISSION"), any());
        verify(items, never()).selectDue(anyLong(), any(), anyInt());
    }

    @Test
    void thresholdPausesBeforeStartingMore() {
        current = finished(7, 3, 0, 0);
        when(jobs.pauseByOwner(eq(9L), eq("me"), eq("THRESHOLD"), any())).thenReturn(1);

        round.run(9L, 1L, "me", new BatchRateLimiter(50));

        verify(jobs).pauseByOwner(eq(9L), eq("me"), eq("THRESHOLD"), any());
        verify(items, never()).selectDue(anyLong(), any(), anyInt());
    }

    @Test
    void canaryPausesInRound() {
        current = job();
        current.setCanarySize(5);
        current.setPendingCount(95);
        current.setSucceededCount(5);
        when(items.countInFlight(9L)).thenReturn(0);
        when(jobs.pauseByOwner(eq(9L), eq("me"), eq("CANARY"), any())).thenReturn(1);

        round.run(9L, 1L, "me", new BatchRateLimiter(50));

        verify(jobs).pauseByOwner(eq(9L), eq("me"), eq("CANARY"), any());
    }

    @Test
    void leaseNotHeldOrJobVanishedStopsWithoutWriting() {
        current = job();
        current.setLeaseOwner("someone-else");
        assertThat(round.run(9L, 1L, "me", new BatchRateLimiter(50)).disposition())
                .isEqualTo(BatchJobRound.Disposition.LOST);

        current = job();
        current.setLeaseUntil(at(NOW.minusSeconds(1)));
        assertThat(round.run(9L, 1L, "me", new BatchRateLimiter(50)).disposition())
                .isEqualTo(BatchJobRound.Disposition.LOST);

        current = null;
        assertThat(round.run(9L, 1L, "me", new BatchRateLimiter(50)).disposition())
                .isEqualTo(BatchJobRound.Disposition.LOST);
        verify(jobs, never()).adjust(anyLong(), any(), any());
        verify(jobs, never()).pauseByOwner(anyLong(), anyString(), anyString(), any());
    }

    @Test
    void terminalJobPastTrackingWindowIsClosedAndReleased() {
        current = job();
        current.setState(BatchJobState.COMPLETED);
        current.setPendingCount(0);
        current.setRunningCount(4);
        current.setSucceededCount(96);
        current.setDeadline(at(NOW.minusSeconds(700)));
        current.setTrackingUntil(at(NOW.minusSeconds(100)));

        assertThat(round.run(9L, 1L, "me", new BatchRateLimiter(50)).disposition())
                .isEqualTo(BatchJobRound.Disposition.RELEASED);
        verify(tracker).closeTracking(any(), eq("me"), eq(NOW));
        verify(jobs).release(9L, "me");
    }

    @Test
    void callErrorsMapToItemStates() {
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.INVOKE_SERVICE,
                ApiException.conflict("DEVICE_DISABLED", "command")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.SKIPPED, "DEVICE_DISABLED"));
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.INVOKE_SERVICE,
                ApiException.notFound("SERVICE_NOT_FOUND", "named", "x")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.FAILED, "SERVICE_NOT_FOUND"));
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.INVOKE_SERVICE,
                ApiException.notFound("DEVICE_NOT_FOUND", "named", "k1")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.SKIPPED, "DEVICE_DELETED"));
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.INVOKE_SERVICE, paramError("{}")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.FAILED, "INVALID_PARAMS"));
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.SET_DESIRED,
                ApiException.badRequest("PROPERTY_NOT_WRITABLE", null, "pac")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.FAILED, "PROPERTY_NOT_WRITABLE"));
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.SET_DESIRED,
                ApiException.badRequest("INVALID_DESIRED", "notObject")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.FAILED, "INVALID_VALUE"));
        assertThat(BatchJobRound.payloadReason(BatchJobType.INVOKE_SERVICE,
                ApiException.notFound("SERVICE_NOT_FOUND", "named", "x"))).isEqualTo("SERVICE_NOT_FOUND");
    }

    /**
     * 国际化 A Review Focus 2：同一抛出点在迁移前（基线 dfdb580）与迁移后得到的明细原因相同。
     * <p>迁移前的异常只剩状态与可空的码（旧工厂已删除），用 {@link Baseline} 表示；判断用基线的函数体
     * {@link #baselinePayloadReason} / {@link #baselineRejectedByCall}（逐字复制自 dfdb580，只把 {@code e.code()} /
     * {@code e.status()} 换成 {@code Baseline} 的字段），与当前实现逐一对照。每对左边是基线的形式，右边是迁移后的同一抛出点。
     */
    @Test
    void payloadReasonUnchangedForNewlyCodedErrors() {
        List<Object[]> pairs = List.of(
                // 指令参数不合格（基线无码 → INVALID_PARAMS 联合说明）
                new Object[] {old(HttpStatus.BAD_REQUEST, null), paramError("{}")},
                new Object[] {old(HttpStatus.BAD_REQUEST, null), paramError("[1]")},
                new Object[] {old(HttpStatus.BAD_REQUEST, null), ApiException.badRequest("SERVICE_REQUIRED")},
                // 期望值不合格（基线无码 → INVALID_DESIRED）
                new Object[] {old(HttpStatus.BAD_REQUEST, null), ApiException.badRequest("INVALID_DESIRED", "notObject")},
                new Object[] {old(HttpStatus.BAD_REQUEST, null), ApiException.badRequestJoined("INVALID_DESIRED",
                        List.of(dev.conduit.server.web.LocalizedMessage.of("message.desiredValue.max", "powerLimit", "100")))},
                // 基线无码的 404（产品 / 设备不存在）→ 新码
                new Object[] {old(HttpStatus.NOT_FOUND, null), ApiException.notFound("PRODUCT_NOT_FOUND", "named", "pk")},
                new Object[] {old(HttpStatus.NOT_FOUND, null), ApiException.notFound("PRODUCT_NOT_FOUND")},
                new Object[] {old(HttpStatus.NOT_FOUND, null), ApiException.notFound("DEVICE_NOT_FOUND", "named", "k1")},
                // 以后任何新码同样不改变原因
                new Object[] {old(HttpStatus.BAD_REQUEST, null), ApiException.badRequest("SOME_NEW_CODE")},
                new Object[] {old(HttpStatus.CONFLICT, null), ApiException.conflict("SOME_NEW_CODE")},
                new Object[] {old(HttpStatus.SERVICE_UNAVAILABLE, null), ApiException.unavailable("SOME_NEW_CODE")},
                // 基线已有的码：迁移后仍原样
                new Object[] {old(HttpStatus.BAD_REQUEST, "PROPERTY_NOT_WRITABLE"),
                        ApiException.badRequest("PROPERTY_NOT_WRITABLE", null, "pac")},
                new Object[] {old(HttpStatus.BAD_REQUEST, "TOO_MANY_PROPERTIES"),
                        ApiException.badRequest("TOO_MANY_PROPERTIES", "perChange", 32)},
                new Object[] {old(HttpStatus.BAD_REQUEST, "SHADOW_TOO_LARGE"), ApiException.badRequest("SHADOW_TOO_LARGE", "bytes")},
                new Object[] {old(HttpStatus.NOT_FOUND, "SERVICE_NOT_FOUND"),
                        ApiException.notFound("SERVICE_NOT_FOUND", "named", "reboot")},
                new Object[] {old(HttpStatus.CONFLICT, "DEVICE_DISABLED"), ApiException.conflict("DEVICE_DISABLED", "desired")},
                new Object[] {old(HttpStatus.CONFLICT, "DEVICE_RETIRED"), ApiException.conflict("DEVICE_RETIRED", "upgrade")},
                new Object[] {old(HttpStatus.CONFLICT, "SUB_DEVICE_VIA_GATEWAY"), ApiException.conflict("SUB_DEVICE_VIA_GATEWAY")},
                new Object[] {old(HttpStatus.BAD_REQUEST, "INVALID_REQUEST"),
                        ApiException.badRequest("INVALID_REQUEST", "upgradePackageRequired")},
                new Object[] {old(HttpStatus.NOT_FOUND, "PACKAGE_NOT_FOUND"), ApiException.notFound("PACKAGE_NOT_FOUND")});
        for (Object[] pair : pairs) {
            Baseline before = (Baseline) pair[0];
            ApiException after = (ApiException) pair[1];
            for (BatchJobType type : BatchJobType.values()) {
                assertThat(BatchJobRound.payloadReason(type, after))
                        .as("payloadReason %s %s", type, after.getMessage())
                        .isEqualTo(baselinePayloadReason(type, before));
                assertThat(BatchJobRound.rejectedByCall(type, after))
                        .as("rejectedByCall %s %s", type, after.getMessage())
                        .isEqualTo(baselineRejectedByCall(type, before));
            }
        }
        // 基线中这些输入的原因（防止基线副本被一起改坏）
        assertThat(BatchJobRound.payloadReason(BatchJobType.SET_DESIRED,
                ApiException.badRequest("INVALID_DESIRED", "notObject"))).isEqualTo("INVALID_VALUE");
        assertThat(BatchJobRound.payloadReason(BatchJobType.INVOKE_SERVICE, paramError("{}")))
                .isEqualTo("INVALID_PARAMS");
        assertThat(BatchJobRound.payloadReason(BatchJobType.SET_DESIRED,
                ApiException.notFound("PRODUCT_NOT_FOUND", "named", "pk"))).isEqualTo("INVALID_VALUE");
        assertThat(BatchJobRound.payloadReason(BatchJobType.SET_DESIRED,
                ApiException.badRequest("PROPERTY_NOT_WRITABLE", null, "pac"))).isEqualTo("PROPERTY_NOT_WRITABLE");
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.INVOKE_SERVICE,
                ApiException.notFound("DEVICE_NOT_FOUND", "named", "k1")).reason()).isEqualTo("DEVICE_DELETED");
    }

    /** 迁移前（基线 dfdb580）异常中按码分支用到的两项：状态与可空的码（旧文字型工厂不带码时为 null）。 */
    private record Baseline(HttpStatus status, String code) {
    }

    private static Baseline old(HttpStatus status, String code) {
        return new Baseline(status, code);
    }

    /** 基线 dfdb580 {@code BatchJobRound.payloadReason} 的函数体（{@code e} 换成 {@link Baseline}）。 */
    private static String baselinePayloadReason(BatchJobType type, Baseline e) {
        return switch (type) {
            case INVOKE_SERVICE -> BatchJobRound.REASON_SERVICE_NOT_FOUND.equals(e.code()) ? BatchJobRound.REASON_SERVICE_NOT_FOUND
                    : BatchJobRound.REASON_INVALID_PARAMS;
            case SET_DESIRED, ROTATE_SECRET, UPGRADE_FIRMWARE -> e.code() != null
                    && e.code().length() <= BatchResultTracker.MAX_REASON ? e.code() : BatchJobRound.REASON_INVALID_VALUE;
        };
    }

    /** 基线 dfdb580 {@code BatchJobRound.rejectedByCall} 的函数体（{@code e} 换成 {@link Baseline}）。 */
    private static BatchJobRound.Verdict baselineRejectedByCall(BatchJobType type, Baseline e) {
        String code = e.code();
        if (BatchJobItem.REASON_DEVICE_DISABLED.equals(code)) {
            return new BatchJobRound.Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_DISABLED);
        }
        if (BatchJobItem.REASON_DEVICE_RETIRED.equals(code)) {
            return new BatchJobRound.Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_RETIRED);
        }
        if (BatchJobItem.REASON_SUB_DEVICE_VIA_GATEWAY.equals(code)) {
            return new BatchJobRound.Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_SUB_DEVICE_VIA_GATEWAY);
        }
        if (BatchJobRound.REASON_SERVICE_NOT_FOUND.equals(code)) {
            return new BatchJobRound.Verdict(BatchItemState.FAILED, BatchJobRound.REASON_SERVICE_NOT_FOUND);
        }
        if (e.status() == HttpStatus.NOT_FOUND) {
            return new BatchJobRound.Verdict(BatchItemState.SKIPPED, BatchJobItem.REASON_DEVICE_DELETED);
        }
        return switch (type) {
            case INVOKE_SERVICE -> new BatchJobRound.Verdict(BatchItemState.FAILED, BatchJobRound.REASON_INVALID_PARAMS);
            case SET_DESIRED, ROTATE_SECRET, UPGRADE_FIRMWARE -> new BatchJobRound.Verdict(BatchItemState.FAILED,
                    code != null && code.length() <= BatchResultTracker.MAX_REASON ? code : BatchJobRound.REASON_INVALID_VALUE);
        };
    }

    /** 指令参数校验的真实异常（迁移后为 INVALID_PARAMS）。 */
    private static ApiException paramError(String params) {
        try {
            dev.conduit.server.command.CommandParamValidator.validate(
                    List.of(new dev.conduit.server.thingmodel.ServiceParam("open", "开阀",
                            dev.conduit.server.thingmodel.DataType.BOOL, true, null, null, null, null, null)),
                    new ObjectMapper().readTree(params));
        } catch (ApiException e) {
            return e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        throw new IllegalStateException("参数应不合格: " + params);
    }

    /** n 台到期设备（seq 1～n，deviceKey k1～kn），设备都存在且启用；认领与回写都成功。 */
    private List<BatchJobItem> dueItems(int n) {
        List<BatchJobItem> due = new ArrayList<>();
        List<Device> rows = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            BatchJobItem it = new BatchJobItem();
            it.setId((long) i);
            it.setDeviceId(100L + i);
            it.setDeviceKey("k" + i);
            it.setSeq(i);
            due.add(it);
            Device d = new Device();
            d.setId(100L + i);
            d.setDeviceKey("k" + i);
            d.setStatus(Device.ENABLED);
            rows.add(d);
        }
        when(items.selectDue(eq(9L), any(), anyInt())).thenReturn(due);
        when(devices.selectBatchIds(any())).thenReturn(rows);
        when(jobs.guardRunning(anyLong(), anyString(), any())).thenReturn(1);
        when(items.claim(anyLong(), any())).thenReturn(1);
        when(items.setRef(anyLong(), anyString(), anyBoolean())).thenReturn(1);
        when(items.backToPending(anyLong(), anyString(), any())).thenReturn(1);
        return due;
    }

    private static BatchJob invokeJob() {
        BatchJob j = job();
        j.setPayload(new ObjectMapper().createObjectNode().put("service", "selfTest"));
        return j;
    }

    private static BatchRateLimiter limiter(int rate) {
        BatchRateLimiter limiter = new BatchRateLimiter(50);
        limiter.allocate(List.of(new BatchRateLimiter.Demand(9L, 1L, rate)), NOW.toEpochMilli());
        return limiter;
    }

    private static Presence on() {
        return new Presence(true, 1L, "10.0.0.1");
    }

    private static Presence off() {
        return new Presence(false, 1L, "");
    }

    @Test
    void offlineDevicesAreDeferredWithoutClaimOrToken() {
        current = invokeJob();
        dueItems(5);
        when(presence.getAll(any())).thenReturn(Map.of("k1", off(), "k2", on(), "k4", on()));
        when(commands.issueForBatch(any(), anyString(), any()))
                .thenReturn(new IssueOutcome(IssueOutcome.Kind.ISSUED, "c-1"));
        BatchRateLimiter limiter = limiter(10);

        round.run(9L, 1L, "me", limiter);

        // 令牌 10 + 离线检查余量 100 = 本轮最多看 110 台
        verify(items).selectDue(eq(9L), any(), eq(110));
        // k1（离线）、k3 / k5（无在线记录）只推后，不认领、不调 A1
        verify(items).deferPending(eq(9L), eq(List.of(1L, 3L, 5L)), eq("DEVICE_OFFLINE"), any());
        verify(items, never()).claim(eq(1L), any());
        verify(items, never()).claim(eq(3L), any());
        verify(items, never()).claim(eq(5L), any());
        verify(commands, times(2)).issueForBatch(any(), anyString(), any());
        // 只有真正下发的 2 台消耗令牌
        assertThat(limiter.acquire(9L, 100, NOW.toEpochMilli())).isEqualTo(8);
    }

    @Test
    void offlineOrFullAnswerFromCommandServiceRefundsToken() {
        current = invokeJob();
        dueItems(3);
        when(presence.getAll(any())).thenReturn(Map.of("k1", on(), "k2", on(), "k3", on()));
        // 读在线状态之后设备刚好掉线 / 未结束指令已满：A1 未建指令
        when(commands.issueForBatch(any(), eq("k1"), any())).thenReturn(new IssueOutcome(IssueOutcome.Kind.OFFLINE, null));
        when(commands.issueForBatch(any(), eq("k2"), any()))
                .thenReturn(new IssueOutcome(IssueOutcome.Kind.TOO_MANY_PENDING, null));
        when(commands.issueForBatch(any(), eq("k3"), any())).thenReturn(new IssueOutcome(IssueOutcome.Kind.ISSUED, "c-3"));
        BatchRateLimiter limiter = limiter(10);

        round.run(9L, 1L, "me", limiter);

        verify(items).backToPending(eq(1L), eq("DEVICE_OFFLINE"), any());
        verify(items).backToPending(eq(2L), eq("TOO_MANY_PENDING"), any());
        assertThat(limiter.acquire(9L, 100, NOW.toEpochMilli())).isEqualTo(9);
    }

    @Test
    void tokensLimitCallsButNotOfflineChecks() {
        current = invokeJob();
        dueItems(5);
        when(presence.getAll(any())).thenReturn(Map.of("k1", on(), "k2", on(), "k3", on(), "k4", on(), "k5", off()));
        when(commands.issueForBatch(any(), anyString(), any()))
                .thenReturn(new IssueOutcome(IssueOutcome.Kind.ISSUED, "c-1"));
        BatchRateLimiter limiter = limiter(2);

        round.run(9L, 1L, "me", limiter);

        // 只有 2 个令牌：在线的 k1 / k2 下发，k3 / k4 留到下一轮；离线的 k5 照样推后
        verify(commands, times(2)).issueForBatch(any(), anyString(), any());
        verify(items, never()).claim(eq(3L), any());
        verify(items, never()).claim(eq(4L), any());
        verify(items).deferPending(eq(9L), eq(List.of(5L)), eq("DEVICE_OFFLINE"), any());
        assertThat(limiter.acquire(9L, 100, NOW.toEpochMilli())).isZero();
    }

    @Test
    void presenceFailureStartsNothingAndKeepsTokens() {
        current = invokeJob();
        dueItems(3);
        when(presence.getAll(any())).thenThrow(new IllegalStateException("redis down"));
        BatchRateLimiter limiter = limiter(10);

        round.run(9L, 1L, "me", limiter);

        verify(items, never()).claim(anyLong(), any());
        verify(items, never()).deferPending(anyLong(), any(), anyString(), any());
        assertThat(limiter.acquire(9L, 100, NOW.toEpochMilli())).isEqualTo(10);
    }

    private static BatchJob rotateJob() {
        BatchJob j = job();
        j.setType(BatchJobType.ROTATE_SECRET);
        j.setPayload(new ObjectMapper().createObjectNode());
        return j;
    }

    @Test
    void retiredDeviceSkippedForEveryType() {
        for (BatchJobType type : BatchJobType.values()) {
            current = job();
            current.setType(type);
            current.setProductId(5L);
            current.setPayload(switch (type) {
                case INVOKE_SERVICE -> new ObjectMapper().createObjectNode().put("service", "selfTest");
                case UPGRADE_FIRMWARE -> new ObjectMapper().createObjectNode().put("packageId", 11)
                        .put("timeoutMinutes", 60);
                case SET_DESIRED, ROTATE_SECRET -> new ObjectMapper().createObjectNode();
            });
            List<BatchJobItem> due = dueItems(1);
            Device retired = new Device();
            retired.setId(101L);
            retired.setDeviceKey("k1");
            retired.setStatus(Device.RETIRED);
            when(devices.selectBatchIds(any())).thenReturn(List.of(retired));
            when(presence.getAll(any())).thenReturn(Map.of("k1", on()));
            when(items.transition(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(1);

            round.run(9L, 1L, "me", limiter(10));

            verify(items).transition(eq(due.getFirst().getId()), eq("PENDING"), eq("SKIPPED"), eq("DEVICE_RETIRED"),
                    any(), any());
            verify(items, never()).claim(anyLong(), any());
            org.mockito.Mockito.clearInvocations(items);
        }
    }

    @Test
    void rotateSetsSecretRotatePermissionDuringCall() {
        current = rotateJob();
        dueItems(1);
        AuthorizedScope scope = mock(AuthorizedScope.class);
        when(identity.check(any())).thenReturn(new BatchRunIdentity.Result(
                new AuthPrincipal(7L, 1L, "ops", "TENANT_ADMIN"), scope, null));
        when(presence.getAll(any())).thenReturn(Map.of("k1", on()));
        List<String> seen = new ArrayList<>();
        when(devices.selectBatchIds(any())).thenAnswer(inv -> {
            if (AuthorizationContext.current() != null) {
                seen.add("precheck:" + AuthorizationContext.current().permission());
            }
            Device d = new Device();
            d.setId(101L);
            d.setDeviceKey("k1");
            d.setStatus(Device.ENABLED);
            return List.of(d);
        });
        when(rotations.issueForBatch(any(), anyString(), any())).thenAnswer(inv -> {
            seen.add("call:" + AuthorizationContext.current().permission());
            return new RotationOutcome(RotationOutcome.Kind.ISSUED, "r-1");
        });

        round.run(9L, 1L, "me", limiter(10));

        assertThat(seen).contains("precheck:device.secret.rotate", "call:device.secret.rotate");
        verify(items).setRef(1L, "r-1", false);
        assertThat(AuthorizationContext.current()).isNull();
    }

    @Test
    void rotateOutcomesMapToItemStatesAndTokens() {
        current = rotateJob();
        dueItems(3);
        when(presence.getAll(any())).thenReturn(Map.of("k1", on(), "k2", on(), "k3", on()));
        when(rotations.issueForBatch(any(), eq("k1"), any()))
                .thenReturn(new RotationOutcome(RotationOutcome.Kind.OFFLINE, null));
        when(rotations.issueForBatch(any(), eq("k2"), any()))
                .thenReturn(new RotationOutcome(RotationOutcome.Kind.DISPATCH_FAILED, "r-2"));
        when(rotations.issueForBatch(any(), eq("k3"), any()))
                .thenThrow(ApiException.conflict("DEVICE_RETIRED", "rotate"));
        when(items.transition(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(1);
        BatchRateLimiter limiter = limiter(10);

        round.run(9L, 1L, "me", limiter);

        verify(items).backToPending(eq(1L), eq("DEVICE_OFFLINE"), any());
        verify(items).transition(eq(2L), eq("RUNNING"), eq("FAILED"), eq("DISPATCH_FAILED"), any(), any());
        verify(items).transition(eq(3L), eq("RUNNING"), eq("SKIPPED"), eq("DEVICE_RETIRED"), any(), any());
        // 离线退还；DISPATCH_FAILED 耗令牌；被拒（409）退还：只有 1 个令牌被消耗
        assertThat(limiter.acquire(9L, 100, NOW.toEpochMilli())).isEqualTo(9);
    }

    private static BatchJob upgradeJob(long packageId) {
        BatchJob j = job();
        j.setType(BatchJobType.UPGRADE_FIRMWARE);
        j.setProductId(5L);
        j.setPayload(new ObjectMapper().createObjectNode().put("packageId", packageId).put("timeoutMinutes", 30));
        return j;
    }

    @Test
    void alreadyAtVersionSkipped() {
        current = upgradeJob(11L);
        List<BatchJobItem> due = dueItems(2);
        Device atTarget = new Device();
        atTarget.setId(101L);
        atTarget.setDeviceKey("k1");
        atTarget.setStatus(Device.ENABLED);
        atTarget.setFirmwareVersion("1.2.0");
        Device older = new Device();
        older.setId(102L);
        older.setDeviceKey("k2");
        older.setStatus(Device.ENABLED);
        older.setFirmwareVersion("1.1.0");
        when(devices.selectBatchIds(any())).thenReturn(List.of(atTarget, older));
        when(presence.getAll(any())).thenReturn(Map.of("k1", on(), "k2", on()));
        when(items.transition(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(1);
        when(upgrades.issueForBatch(any(), eq("k2"), eq(11L), eq(30), any()))
                .thenReturn(new UpgradeOutcome(UpgradeOutcome.Kind.ISSUED, "u-2"));
        BatchRateLimiter limiter = limiter(10);

        round.run(9L, 1L, "me", limiter);

        // 已是目标版本：预检 SKIPPED，不认领、不调用
        verify(items).transition(eq(due.getFirst().getId()), eq("PENDING"), eq("SKIPPED"), eq("ALREADY_AT_VERSION"),
                any(), any());
        verify(items, never()).claim(eq(1L), any());
        verify(upgrades, never()).issueForBatch(any(), eq("k1"), anyLong(), anyInt(), any());
        // 升级有效期上限为任务跟踪截止
        verify(upgrades).issueForBatch(any(), eq("k2"), eq(11L), eq(30), eq(current.getTrackingUntil().toInstant()));
        verify(items).setRef(2L, "u-2", false);
        assertThat(limiter.acquire(9L, 100, NOW.toEpochMilli())).isEqualTo(9);
    }

    private static Presence viaGateway() {
        return new Presence(true, 1L, "", PresenceStore.viaGateway("gw-1"));
    }

    @Test
    void rotateAndUpgradeSkipSubDevicesOnlineViaGateway() {
        for (BatchJob j : List.of(rotateJob(), upgradeJob(11L))) {
            org.mockito.Mockito.clearInvocations(items, rotations, upgrades);
            current = j;
            dueItems(2);
            when(presence.getAll(any())).thenReturn(Map.of("k1", viaGateway(), "k2", on()));
            when(items.transition(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(1);
            when(rotations.issueForBatch(any(), eq("k2"), any()))
                    .thenReturn(new RotationOutcome(RotationOutcome.Kind.ISSUED, "r-2"));
            when(upgrades.issueForBatch(any(), eq("k2"), anyLong(), anyInt(), any()))
                    .thenReturn(new UpgradeOutcome(UpgradeOutcome.Kind.ISSUED, "u-2"));
            BatchRateLimiter limiter = limiter(10);

            round.run(9L, 1L, "me", limiter);

            // 经网关在线：复用离线检查那次在线状态读，直接 SKIPPED，不认领、不调用、不耗令牌
            verify(items).transition(eq(1L), eq("PENDING"), eq("SKIPPED"), eq("SUB_DEVICE_VIA_GATEWAY"), any(), any());
            verify(items, never()).claim(eq(1L), any());
            verify(rotations, never()).issueForBatch(any(), eq("k1"), any());
            verify(upgrades, never()).issueForBatch(any(), eq("k1"), anyLong(), anyInt(), any());
            verify(items, never()).deferPending(anyLong(), any(), anyString(), any());
            assertThat(limiter.acquire(9L, 100, NOW.toEpochMilli())).isEqualTo(9);
        }
    }

    @Test
    void invokeServiceStillCallsSubDevicesOnlineViaGateway() {
        current = invokeJob();
        dueItems(1);
        when(presence.getAll(any())).thenReturn(Map.of("k1", viaGateway()));
        when(commands.issueForBatch(any(), anyString(), any()))
                .thenReturn(new IssueOutcome(IssueOutcome.Kind.ISSUED, "c-1"));

        round.run(9L, 1L, "me", limiter(10));

        verify(commands).issueForBatch(any(), eq("k1"), any());
        verify(items).setRef(1L, "c-1", false);
    }

    @Test
    void viaGatewayAnswerFromCallIsSkipped() {
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.ROTATE_SECRET,
                ApiException.conflict("SUB_DEVICE_VIA_GATEWAY")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.SKIPPED, "SUB_DEVICE_VIA_GATEWAY"));
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.UPGRADE_FIRMWARE,
                ApiException.conflict("SUB_DEVICE_VIA_GATEWAY")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.SKIPPED, "SUB_DEVICE_VIA_GATEWAY"));
    }

    @Test
    void deletedPackagePausesJob() {
        current = upgradeJob(12L); // 包 12 不存在（已删除）
        dueItems(2);
        when(jobs.pauseByOwner(anyLong(), anyString(), anyString(), any())).thenReturn(1);

        round.run(9L, 1L, "me", limiter(10));

        verify(jobs).pauseByOwner(eq(9L), eq("me"), eq("PACKAGE_DELETED"), any());
        verify(items, never()).selectDue(anyLong(), any(), anyInt());
        verify(items, never()).claim(anyLong(), any());
        verify(upgrades, never()).issueForBatch(any(), anyString(), anyLong(), anyInt(), any());
    }

    @Test
    void upgradeOutcomesMapToItemStatesAndTokens() {
        current = upgradeJob(11L);
        dueItems(4);
        when(presence.getAll(any())).thenReturn(Map.of("k1", on(), "k2", on(), "k3", on(), "k4", on()));
        when(upgrades.issueForBatch(any(), eq("k1"), anyLong(), anyInt(), any()))
                .thenReturn(new UpgradeOutcome(UpgradeOutcome.Kind.OFFLINE, null));
        when(upgrades.issueForBatch(any(), eq("k2"), anyLong(), anyInt(), any()))
                .thenReturn(new UpgradeOutcome(UpgradeOutcome.Kind.ALREADY_AT_VERSION, null));
        when(upgrades.issueForBatch(any(), eq("k3"), anyLong(), anyInt(), any()))
                .thenReturn(new UpgradeOutcome(UpgradeOutcome.Kind.DISPATCH_FAILED, "u-3"));
        // 包在预检与调用之间被删除：退回待执行（下一轮暂停任务），不记终态
        when(upgrades.issueForBatch(any(), eq("k4"), anyLong(), anyInt(), any()))
                .thenThrow(ApiException.notFound("PACKAGE_NOT_FOUND"));
        when(items.backToPending(anyLong(), any(), any())).thenReturn(1);
        when(items.transition(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(1);
        BatchRateLimiter limiter = limiter(10);

        round.run(9L, 1L, "me", limiter);

        verify(items).backToPending(eq(1L), eq("DEVICE_OFFLINE"), any());
        verify(items).transition(eq(2L), eq("RUNNING"), eq("SKIPPED"), eq("ALREADY_AT_VERSION"), any(), any());
        verify(items).transition(eq(3L), eq("RUNNING"), eq("FAILED"), eq("DISPATCH_FAILED"), any(), any());
        verify(items).backToPending(eq(4L), isNull(), isNull());
        // 只有 DISPATCH_FAILED 消耗令牌
        assertThat(limiter.acquire(9L, 100, NOW.toEpochMilli())).isEqualTo(9);
    }

    @Test
    void terminalUpgradeJobKeptWhileTimedOutUnknownRewritable() {
        current = upgradeJob(11L);
        current.setState(BatchJobState.COMPLETED);
        current.setPendingCount(0);
        current.setRunningCount(0);
        current.setUnknownCount(1);
        when(items.countRewritable(9L, "TIMED_OUT")).thenReturn(1);
        assertThat(round.run(9L, 1L, "me", limiter(10)).disposition()).isEqualTo(BatchJobRound.Disposition.KEEP);

        when(items.countRewritable(9L, "TIMED_OUT")).thenReturn(0);
        assertThat(round.run(9L, 1L, "me", limiter(10)).disposition()).isEqualTo(BatchJobRound.Disposition.RELEASED);
    }

    @Test
    void rewriteAfterResumeDoesNotPauseAgain() {
        // 继续时：成功 20、失败 0、未知 10（基线）
        BatchJob j = finished(20, 0, 10, 0);
        j.setThresholdBaseSucceeded(20);
        j.setThresholdBaseUnknown(10);
        // 之后没有新设备结束，只是 10 台 UNKNOWN 被迟到回执改写为 FAILED：样本 0，不暂停
        j.setUnknownCount(0);
        j.setFailedCount(10);
        assertThat(BatchJobRound.thresholdExceeded(j)).isFalse();
        // 再新结束 10 台且都成功：样本 10，失败增量 10（改写确定的失败照计、不被掩盖）→ 超过阈值
        j.setSucceededCount(30);
        assertThat(BatchJobRound.thresholdExceeded(j)).isTrue();
    }
}
