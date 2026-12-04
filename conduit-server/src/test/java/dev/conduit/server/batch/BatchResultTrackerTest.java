package dev.conduit.server.batch;

import dev.conduit.server.batch.BatchResultTracker.Transition;
import dev.conduit.server.command.DeviceCommand;
import dev.conduit.server.credential.CredentialRotation;
import dev.conduit.server.credential.CredentialRotationMapper;
import dev.conduit.server.command.DeviceCommandMapper;
import dev.conduit.server.ota.OtaUpgrade;
import dev.conduit.server.ota.OtaUpgradeMapper;
import dev.conduit.server.shadow.DeviceShadow;
import dev.conduit.server.shadow.DeviceShadowMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link BatchResultTracker}（spec 4.3）：指令状态与影子确认到设备终态的映射、UNKNOWN 被改写时的计数调整、跟踪期满收口、
 * 失去租约时整批回滚。
 */
class BatchResultTrackerTest {

    private static final Instant NOW = Instant.parse("2026-12-03T08:00:00Z");

    private BatchJobMapper jobs;
    private BatchJobItemMapper items;
    private DeviceCommandMapper commands;
    private DeviceShadowMapper shadows;
    private CredentialRotationMapper rotations;
    private OtaUpgradeMapper upgrades;
    private BatchResultTracker tracker;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        jobs = mock(BatchJobMapper.class);
        items = mock(BatchJobItemMapper.class);
        commands = mock(DeviceCommandMapper.class);
        shadows = mock(DeviceShadowMapper.class);
        rotations = mock(CredentialRotationMapper.class);
        upgrades = mock(OtaUpgradeMapper.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        tracker = new BatchResultTracker(jobs, items, commands, shadows, rotations, upgrades, tx, BatchProperties.defaults());
        when(jobs.guard(anyLong(), anyString(), any())).thenReturn(1);
        when(items.transition(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(1);
    }

    private static BatchJobItem item(long id, BatchItemState state, String ref, Long deviceId) {
        BatchJobItem i = new BatchJobItem();
        i.setId(id);
        i.setState(state);
        i.setRefId(ref);
        i.setDeviceId(deviceId);
        i.setDeviceKey("dk-" + id);
        return i;
    }

    private static DeviceCommand command(String id, String status) {
        DeviceCommand c = new DeviceCommand();
        c.setId(id);
        c.setStatus(status);
        return c;
    }

    private static BatchJob job(BatchJobType type) {
        BatchJob j = new BatchJob();
        j.setId(9L);
        j.setTenantId(1L);
        j.setType(type);
        j.setTrackingUntil(OffsetDateTime.ofInstant(NOW.plusSeconds(600), ZoneOffset.UTC));
        return j;
    }

    @Test
    void commandStatusesMapToItemStates() {
        BatchJobItem running = item(1, BatchItemState.RUNNING, "c-1", 5L);
        assertThat(BatchResultTracker.mapCommand(running, command("c-1", "SUCCEEDED")))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.SUCCEEDED, null, null));

        DeviceCommand failed = command("c-1", "FAILED");
        failed.setReplyCode(2);
        failed.setReplyMessage("自检失败");
        assertThat(BatchResultTracker.mapCommand(running, failed))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.FAILED, "DEVICE_FAILED", "code=2: 自检失败"));

        DeviceCommand notSent = command("c-1", "NOT_SENT");
        notSent.setFailureReason("NO_SUBSCRIBER");
        assertThat(BatchResultTracker.mapCommand(running, notSent))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.UNKNOWN, "NO_SUBSCRIBER", "NOT_SENT"));
        assertThat(BatchResultTracker.mapCommand(running, command("c-1", "TIMED_OUT")))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.UNKNOWN, "TIMED_OUT", "TIMED_OUT"));

        // 尚未结束的指令不改写
        assertThat(BatchResultTracker.mapCommand(running, command("c-1", "PENDING"))).isEmpty();
        assertThat(BatchResultTracker.mapCommand(running, command("c-1", "SENT"))).isEmpty();
        // 指令查不到（设备删除级联）→ SKIPPED(DEVICE_DELETED)
        assertThat(BatchResultTracker.mapCommand(running, null))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.SKIPPED, "DEVICE_DELETED", null));
    }

    @Test
    void unknownFromProvisionalStatesIsRewrittenByLaterEvidenceOnly() {
        BatchJobItem unknown = item(2, BatchItemState.UNKNOWN, "c-2", 5L);
        assertThat(BatchResultTracker.mapCommand(unknown, command("c-2", "SUCCEEDED")))
                .contains(new Transition(2, BatchItemState.UNKNOWN, BatchItemState.SUCCEEDED, null, null));
        assertThat(BatchResultTracker.mapCommand(unknown, command("c-2", "FAILED")).map(Transition::to))
                .contains(BatchItemState.FAILED);
        // 仍是暂定终态、被 SENT 报告复活、或已查不到：保持 UNKNOWN
        assertThat(BatchResultTracker.mapCommand(unknown, command("c-2", "TIMED_OUT"))).isEmpty();
        assertThat(BatchResultTracker.mapCommand(unknown, command("c-2", "SENT"))).isEmpty();
        assertThat(BatchResultTracker.mapCommand(unknown, null)).isEmpty();
        // 其他终态不参与
        assertThat(BatchResultTracker.mapCommand(item(3, BatchItemState.SUCCEEDED, "c-3", 5L), command("c-3", "FAILED")))
                .isEmpty();
    }

    private static CredentialRotation rotation(String state, String reason) {
        CredentialRotation r = new CredentialRotation();
        r.setId("r-1");
        r.setState(state);
        r.setReason(reason);
        return r;
    }

    @Test
    void rotationStatesMapToItemStates() {
        BatchJobItem running = item(1, BatchItemState.RUNNING, "r-1", 5L);

        assertThat(BatchResultTracker.mapRotation(running, rotation("COMPLETED", null)))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.SUCCEEDED, null, null));
        CredentialRotation rejected = rotation("REJECTED", null);
        rejected.setDeviceCode(5);
        rejected.setDeviceMessage("flash full");
        assertThat(BatchResultTracker.mapRotation(running, rejected))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.FAILED, "REJECTED",
                        "code=5: flash full"));
        assertThat(BatchResultTracker.mapRotation(running, rotation("EXPIRED", "NO_ACK")))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.FAILED, "NO_ACK", null));
        assertThat(BatchResultTracker.mapRotation(running, rotation("EXPIRED", "NO_RECONNECT")).orElseThrow())
                .satisfies(t -> {
                    assertThat(t.to()).isEqualTo(BatchItemState.UNKNOWN);
                    assertThat(t.reason()).isEqualTo("EXPIRED");
                });
        assertThat(BatchResultTracker.mapRotation(running, rotation("CANCELLED", "RETIRED")).orElseThrow())
                .satisfies(t -> {
                    assertThat(t.to()).isEqualTo(BatchItemState.UNKNOWN);
                    assertThat(t.reason()).isEqualTo("RETIRED");
                });
        // 手动取消没有原因：取状态
        assertThat(BatchResultTracker.mapRotation(running, rotation("CANCELLED", null)).orElseThrow().reason())
                .isEqualTo("CANCELLED");
        assertThat(BatchResultTracker.mapRotation(running, rotation("SUPERSEDED", null)).orElseThrow())
                .satisfies(t -> {
                    assertThat(t.to()).isEqualTo(BatchItemState.UNKNOWN);
                    assertThat(t.reason()).isEqualTo("SUPERSEDED");
                });
        // 进行中不变
        assertThat(BatchResultTracker.mapRotation(running, rotation("PENDING", null))).isEmpty();
        assertThat(BatchResultTracker.mapRotation(running, rotation("ACKED", null))).isEmpty();
        // 查不到（设备删除级联）
        assertThat(BatchResultTracker.mapRotation(running, null))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.SKIPPED, "DEVICE_DELETED", null));
        // 不可改写：已是 UNKNOWN 的记录不再变
        assertThat(BatchResultTracker.mapRotation(item(2, BatchItemState.UNKNOWN, "r-1", 5L),
                rotation("COMPLETED", null))).isEmpty();
    }

    private static OtaUpgrade upgrade(String state, String reason) {
        OtaUpgrade u = new OtaUpgrade();
        u.setId("u-1");
        u.setState(state);
        u.setReason(reason);
        return u;
    }

    @Test
    void upgradeStatesMapToItemStates() {
        BatchJobItem running = item(1, BatchItemState.RUNNING, "u-1", 5L);

        assertThat(BatchResultTracker.mapUpgrade(running, upgrade("SUCCEEDED", null)))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.SUCCEEDED, null, null));
        OtaUpgrade failed = upgrade("FAILED", null);
        failed.setDeviceCode(7);
        failed.setDeviceMessage("flash write error");
        assertThat(BatchResultTracker.mapUpgrade(running, failed))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.FAILED, "DEVICE_FAILED",
                        "code=7: flash write error"));
        assertThat(BatchResultTracker.mapUpgrade(running, upgrade("TIMED_OUT", "NO_ACK")))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.FAILED, "NO_ACK", null));
        assertThat(BatchResultTracker.mapUpgrade(running, upgrade("TIMED_OUT", "NO_RESULT")))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.UNKNOWN, "TIMED_OUT", "NO_RESULT"));
        assertThat(BatchResultTracker.mapUpgrade(running, upgrade("CANCELLED", "SUPERSEDED")))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.UNKNOWN, "SUPERSEDED", "CANCELLED"));
        // 人工取消没有原因：记 CANCELLED
        assertThat(BatchResultTracker.mapUpgrade(running, upgrade("CANCELLED", null)).orElseThrow().reason())
                .isEqualTo("CANCELLED");
        // 进行中不变
        assertThat(BatchResultTracker.mapUpgrade(running, upgrade("NOTIFIED", null))).isEmpty();
        assertThat(BatchResultTracker.mapUpgrade(running, upgrade("IN_PROGRESS", null))).isEmpty();
        // 查不到（设备删除级联）
        assertThat(BatchResultTracker.mapUpgrade(running, null))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.SKIPPED, "DEVICE_DELETED", null));
    }

    @Test
    void timedOutUnknownRewrittenToSuccess() {
        BatchJobItem unknown = item(2, BatchItemState.UNKNOWN, "u-1", 5L);
        unknown.setReason("TIMED_OUT");
        assertThat(BatchResultTracker.mapUpgrade(unknown, upgrade("SUCCEEDED", null)))
                .contains(new Transition(2, BatchItemState.UNKNOWN, BatchItemState.SUCCEEDED, null, null));
        // 仍是 TIMED_OUT 或已查不到：保持 UNKNOWN
        assertThat(BatchResultTracker.mapUpgrade(unknown, upgrade("TIMED_OUT", "NO_RESULT"))).isEmpty();
        assertThat(BatchResultTracker.mapUpgrade(unknown, null)).isEmpty();
        // 来自取消的 UNKNOWN 不可改写
        BatchJobItem cancelled = item(3, BatchItemState.UNKNOWN, "u-1", 5L);
        cancelled.setReason("SUPERSEDED");
        assertThat(BatchResultTracker.mapUpgrade(cancelled, upgrade("SUCCEEDED", null))).isEmpty();

        // 跟踪期内只取原因为 TIMED_OUT 的 UNKNOWN
        BatchJob job = job(BatchJobType.UPGRADE_FIRMWARE);
        when(items.selectTracked(eq(9L), eq(0L), eq(true), eq("TIMED_OUT"), anyInt())).thenReturn(List.of(unknown));
        when(upgrades.selectBatchIds(any())).thenReturn(List.of(upgrade("SUCCEEDED", null)));
        assertThat(tracker.advance(job, "me", NOW)).isEqualTo(1);
        ArgumentCaptor<BatchCounts> delta = ArgumentCaptor.forClass(BatchCounts.class);
        verify(jobs).adjust(eq(9L), delta.capture(), any());
        assertThat(delta.getValue().getUnknown()).isEqualTo(-1);
        assertThat(delta.getValue().getSucceeded()).isEqualTo(1);
    }

    @Test
    void noAckFailureNotRewritten() {
        BatchJobItem failed = item(4, BatchItemState.FAILED, "u-1", 5L);
        failed.setReason("NO_ACK");
        assertThat(BatchResultTracker.mapUpgrade(failed, upgrade("SUCCEEDED", null))).isEmpty();
        // 跟踪期满收口：升级为 NO_RESULT
        when(items.closeRunning(eq(9L), eq("NO_RESULT"), any())).thenReturn(1);
        assertThat(tracker.closeTracking(job(BatchJobType.UPGRADE_FIRMWARE), "me", NOW)).isEqualTo(1);
    }

    @Test
    void shadowAckAndRejectionMapByVersion() {
        BatchJobItem running = item(1, BatchItemState.RUNNING, "7", 5L);
        DeviceShadow s = new DeviceShadow();
        s.setDeviceId(5L);
        s.setVersion(8L);
        s.setAckedVersion(6L);
        assertThat(BatchResultTracker.mapShadow(running, s)).isEmpty();

        // 确认了更新的版本：本任务写入的值已一并下发
        s.setAckedVersion(8L);
        assertThat(BatchResultTracker.mapShadow(running, s).map(Transition::to)).contains(BatchItemState.SUCCEEDED);

        s.setAckedVersion(6L);
        s.setRejectedVersion(7L);
        s.setRejectCode(3);
        s.setRejectMessage("超出额定功率");
        assertThat(BatchResultTracker.mapShadow(running, s))
                .contains(new Transition(1, BatchItemState.RUNNING, BatchItemState.FAILED, "REJECTED", "code=3: 超出额定功率"));

        // 拒绝的是更早的版本：仍等待
        s.setRejectedVersion(6L);
        assertThat(BatchResultTracker.mapShadow(running, s)).isEmpty();

        // 设备已删除
        assertThat(BatchResultTracker.mapShadow(item(4, BatchItemState.RUNNING, "7", null), null))
                .contains(new Transition(4, BatchItemState.RUNNING, BatchItemState.SKIPPED, "DEVICE_DELETED", null));
    }

    @Test
    void rewritingUnknownToSucceededAdjustsCounters() {
        BatchJob job = job(BatchJobType.INVOKE_SERVICE);
        when(items.selectTracked(eq(9L), eq(0L), eq(true), isNull(), anyInt())).thenReturn(List.of(
                item(1, BatchItemState.UNKNOWN, "c-1", 5L),
                item(2, BatchItemState.RUNNING, "c-2", 6L),
                item(3, BatchItemState.RUNNING, "c-3", 7L)));
        when(commands.selectBatchIds(any())).thenReturn(List.of(command("c-1", "SUCCEEDED"), command("c-2", "FAILED"),
                command("c-3", "SENT"))); // c-3 未结束

        assertThat(tracker.advance(job, "me", NOW)).isEqualTo(2);

        ArgumentCaptor<BatchCounts> delta = ArgumentCaptor.forClass(BatchCounts.class);
        verify(jobs).adjust(eq(9L), delta.capture(), any());
        assertThat(delta.getValue().getUnknown()).isEqualTo(-1);
        assertThat(delta.getValue().getRunning()).isEqualTo(-1);
        assertThat(delta.getValue().getSucceeded()).isEqualTo(1);
        assertThat(delta.getValue().getFailed()).isEqualTo(1);
    }

    @Test
    void onlyActuallyChangedRowsAreCounted() {
        BatchJob job = job(BatchJobType.INVOKE_SERVICE);
        when(items.selectTracked(anyLong(), anyLong(), anyBoolean(), any(), anyInt()))
                .thenReturn(List.of(item(1, BatchItemState.RUNNING, "c-1", 5L)));
        when(commands.selectBatchIds(any())).thenReturn(List.of(command("c-1", "SUCCEEDED")));
        when(items.transition(anyLong(), anyString(), anyString(), any(), any(), any())).thenReturn(0);

        assertThat(tracker.advance(job, "me", NOW)).isZero();
        verify(jobs, never()).adjust(anyLong(), any(), any());
    }

    @Test
    void afterTrackingWindowUnknownIsNoLongerRewritable() {
        BatchJob job = job(BatchJobType.INVOKE_SERVICE);
        job.setTrackingUntil(OffsetDateTime.ofInstant(NOW.minusSeconds(1), ZoneOffset.UTC));
        tracker.advance(job, "me", NOW);
        verify(items).selectTracked(eq(9L), eq(0L), eq(false), any(), anyInt());

        // SET_DESIRED 没有可改写的 UNKNOWN
        tracker.advance(job(BatchJobType.SET_DESIRED), "me", NOW);
        verify(items, never()).selectTracked(eq(9L), anyLong(), eq(true), any(), anyInt());
    }

    @Test
    void closingTrackingMarksRunningUnknown() {
        when(items.closeRunning(eq(9L), eq("NOT_ACKED"), any())).thenReturn(3);
        assertThat(tracker.closeTracking(job(BatchJobType.SET_DESIRED), "me", NOW)).isEqualTo(3);
        ArgumentCaptor<BatchCounts> delta = ArgumentCaptor.forClass(BatchCounts.class);
        verify(jobs).adjust(eq(9L), delta.capture(), any());
        assertThat(delta.getValue().getRunning()).isEqualTo(-3);
        assertThat(delta.getValue().getUnknown()).isEqualTo(3);

        when(items.closeRunning(eq(9L), eq("NO_RESULT"), any())).thenReturn(0);
        assertThat(tracker.closeTracking(job(BatchJobType.INVOKE_SERVICE), "me", NOW)).isZero();
    }

    @Test
    void lostLeaseRollsBackTheWholeBatch() {
        when(jobs.guard(anyLong(), anyString(), any())).thenReturn(0);
        BatchJob job = job(BatchJobType.INVOKE_SERVICE);
        when(items.selectTracked(anyLong(), anyLong(), anyBoolean(), any(), anyInt()))
                .thenReturn(List.of(item(1, BatchItemState.RUNNING, "c-1", 5L)));
        when(commands.selectBatchIds(any())).thenReturn(List.of(command("c-1", "SUCCEEDED")));

        assertThatThrownBy(() -> tracker.advance(job, "me", NOW)).isInstanceOf(BatchLeaseLostException.class);
        verify(items, never()).transition(anyLong(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void replyDetailIsTruncated() {
        assertThat(BatchResultTracker.replyDetail(1, null)).isEqualTo("code=1");
        assertThat(BatchResultTracker.replyDetail(1, "x".repeat(400))).hasSize(256);
        assertThat(BatchResultTracker.truncate(null, 3)).isNull();
        assertThat(Optional.ofNullable(BatchResultTracker.truncate("abc", 3))).contains("abc");
    }
}
