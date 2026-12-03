package dev.conduit.server.batch;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.command.CommandService;
import dev.conduit.server.device.DeviceMapper;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link BatchJobRound}（spec 5.2）：失败率只计「继续」之后的样本且样本不足不判、灰度首批结束（含等上线）暂停、在途上限与灰度配额、
 * 到截止时间转 EXPIRED（含暂停中的任务）、执行身份失权转 PAUSED(PERMISSION)、失去租约即停、调用错误码到设备终态的映射。
 */
class BatchJobRoundTest {

    private static final Instant NOW = Instant.parse("2026-12-03T08:00:00Z");

    private BatchJobMapper jobs;
    private BatchJobItemMapper items;
    private BatchRunIdentity identity;
    private BatchResultTracker tracker;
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
        round = new BatchJobRound(jobs, items, mock(DeviceMapper.class), mock(CommandService.class),
                mock(ShadowService.class), identity, tracker, mock(BatchRecovery.class), tx,
                Clock.fixed(NOW, ZoneOffset.UTC), BatchProperties.defaults());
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
                new ApiException(HttpStatus.CONFLICT, "停用", "DEVICE_DISABLED")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.SKIPPED, "DEVICE_DISABLED"));
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.INVOKE_SERVICE,
                new ApiException(HttpStatus.NOT_FOUND, "x", "SERVICE_NOT_FOUND")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.FAILED, "SERVICE_NOT_FOUND"));
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.INVOKE_SERVICE, ApiException.notFound("设备不存在")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.SKIPPED, "DEVICE_DELETED"));
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.INVOKE_SERVICE, ApiException.badRequest("参数不合格")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.FAILED, "INVALID_PARAMS"));
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.SET_DESIRED,
                new ApiException(HttpStatus.BAD_REQUEST, "x", "PROPERTY_NOT_WRITABLE")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.FAILED, "PROPERTY_NOT_WRITABLE"));
        assertThat(BatchJobRound.rejectedByCall(BatchJobType.SET_DESIRED, ApiException.badRequest("值不合格")))
                .isEqualTo(new BatchJobRound.Verdict(BatchItemState.FAILED, "INVALID_VALUE"));
        assertThat(BatchJobRound.payloadReason(BatchJobType.INVOKE_SERVICE,
                new ApiException(HttpStatus.NOT_FOUND, "x", "SERVICE_NOT_FOUND"))).isEqualTo("SERVICE_NOT_FOUND");
    }
}
