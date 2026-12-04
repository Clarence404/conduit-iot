package dev.conduit.server.credential;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.credential.CredentialDtos.ActiveRotationView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 结束设备进行中的密钥轮换：重置密钥、停用、退役、取代、取消、确认拒绝、过期共用（V0.4-B Task 3、4、5）。
 * 另提供设备视图用的批量查询（{@link #findActive}）。在当前租户上下文中执行（Mapper 受租户过滤）。
 */
@Component
public class ActiveRotations {

    private static final Logger log = LoggerFactory.getLogger(ActiveRotations.class);

    private final CredentialRotationMapper rotations;

    public ActiveRotations(CredentialRotationMapper rotations) {
        this.rotations = rotations;
    }

    /**
     * 把该设备 PENDING / ACKED 的轮换改为 toState（写原因与 completed_at），并清空设备的三列待生效密钥。
     * 没有进行中的轮换时仍清空待生效列（保持「没有进行中轮换就没有待生效密钥」），返回 empty。
     * <p><b>前置条件</b>：在事务内，且调用方已 {@code select … for update} 锁住设备行（锁顺序设备行 → 轮换行）。
     * 提交后清身份缓存由调用方负责。
     *
     * @param toState 终态之一：REJECTED、EXPIRED、CANCELLED、SUPERSEDED（COMPLETED 只由鉴权提升写入）
     * @param reason  原因码（REASON_*），可为 null
     * @return 被结束的轮换 id
     * @throws IllegalArgumentException toState 不是可由此结束的终态
     * @throws IllegalStateException    不在事务内
     */
    public Optional<String> end(long deviceId, String toState, String reason, OffsetDateTime at) {
        if (!CredentialRotation.TERMINAL_STATES.contains(toState) || CredentialRotation.COMPLETED.equals(toState)) {
            throw new IllegalArgumentException("不能以此状态结束轮换: " + toState);
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("结束轮换必须在事务内并先锁设备行");
        }
        String id = rotations.findActiveId(deviceId);
        String pending = rotations.findPendingRotationId(deviceId);
        if (!Objects.equals(id, pending)) {
            // 数据不一致：进行中的轮换与设备行上的待生效密钥不属于同一次轮换，仍照常清空（保持不变量），留痕排查
            log.warn("Device {} pending secret belongs to rotation {} but active rotation is {}, clearing anyway",
                    deviceId, pending, id);
        }
        rotations.clearPending(deviceId);
        if (id == null) {
            return Optional.empty();
        }
        rotations.finish(id, toState, reason, at);
        log.debug("Rotation {} of device {} ended as {}", id, deviceId, toState);
        return Optional.of(id);
    }

    /**
     * 批量查询设备进行中（PENDING / ACKED）的轮换，一次查询（设备视图用）。在当前租户上下文中执行。
     *
     * @param deviceIds 设备 id；空集合不查库
     * @return 设备 id 到进行中轮换摘要；没有进行中轮换的设备不在其中
     */
    public Map<Long, ActiveRotationView> findActive(Collection<Long> deviceIds) {
        if (deviceIds == null || deviceIds.isEmpty()) {
            return Map.of();
        }
        List<CredentialRotation> rows = rotations.selectList(new LambdaQueryWrapper<CredentialRotation>()
                .select(CredentialRotation::getId, CredentialRotation::getDeviceId, CredentialRotation::getState,
                        CredentialRotation::getExpiresAt)
                .in(CredentialRotation::getDeviceId, deviceIds)
                .in(CredentialRotation::getState, CredentialRotation.ACTIVE_STATES));
        Map<Long, ActiveRotationView> result = new HashMap<>();
        if (rows != null) {
            for (CredentialRotation r : rows) {
                result.put(r.getDeviceId(), new ActiveRotationView(r.getId(), r.getState(), r.getExpiresAt()));
            }
        }
        return result;
    }
}
