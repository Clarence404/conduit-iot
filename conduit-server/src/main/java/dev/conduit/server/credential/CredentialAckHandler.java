package dev.conduit.server.credential;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.credential.CredentialAckParser.CredentialAck;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;

/**
 * 设备凭据轮换确认（{@code up/credential}）的处理（V0.4-B spec 4.3）：由流水线在本批属性写库并 ACK 之后调用，
 * 租户取自身份缓存（可信），不信任消息内容。
 * <p>在该租户上下文的事务中按 deviceKey 找到设备并锁设备行（锁顺序设备行 → 轮换行），再按设备 + id 找轮换（防止设备
 * 伪造他人的轮换 id）。只改 PENDING：code 0 → ACKED；非 0 → REJECTED 并清空待生效列（仍属于该轮换时），提交后清身份缓存。
 * 对 ACKED 或已结束的轮换（重复确认、迟到确认、设备已用新密钥连上而先完成）不改字段、不进死信。
 * <p>数据库异常原样抛出：流水线按可恢复错误处理（不 ACK、不进死信，等认领重投）。日志只记轮换 id、设备与结论。
 */
@Component
public class CredentialAckHandler {

    private static final Logger log = LoggerFactory.getLogger(CredentialAckHandler.class);

    private final DeviceMapper devices;
    private final CredentialRotationMapper rotations;
    private final DeviceIdentityCache identityCache;
    private final TransactionTemplate tx;
    private final Clock clock;

    public CredentialAckHandler(DeviceMapper devices, CredentialRotationMapper rotations,
                                DeviceIdentityCache identityCache, TransactionTemplate tx, Clock clock) {
        this.devices = devices;
        this.rotations = rotations;
        this.identityCache = identityCache;
        this.tx = tx;
        this.clock = clock;
    }

    /** 事务内的结论。 */
    private enum Result {
        /** 找不到该租户下的设备或该设备的轮换。 */
        UNKNOWN,
        /** 轮换已不是 PENDING，或条件更新落空：不改字段。 */
        UNCHANGED,
        /** PENDING → ACKED。 */
        ACKED,
        /** PENDING → REJECTED，已清待生效列。 */
        REJECTED
    }

    /**
     * 应用一条确认。
     *
     * @param tenantId  可信的租户 id（身份缓存）
     * @param deviceKey 设备 Key
     * @param ack       已解析的确认
     * @return 找到属于该租户、该设备的轮换返回 true（含不改字段的情形）；找不到返回 false（调用方进死信 UNKNOWN_ROTATION）
     * @throws org.springframework.dao.DataAccessException 数据库不可用等（可恢复，由流水线留待重投）
     */
    public boolean apply(long tenantId, String deviceKey, CredentialAck ack) {
        Result result = TenantContext.callAs(tenantId, () -> tx.execute(status -> applyLocked(deviceKey, ack)));
        switch (result) {
            case UNKNOWN -> {
                log.debug("Credential ack for unknown rotation: id={} deviceKey={}", ack.id(), deviceKey);
                return false;
            }
            case REJECTED -> {
                evictQuietly(deviceKey);
                log.debug("Credential rotation rejected by device: id={} deviceKey={} code={}", ack.id(), deviceKey,
                        ack.code());
            }
            case ACKED -> log.debug("Credential rotation acked: id={} deviceKey={}", ack.id(), deviceKey);
            case UNCHANGED -> log.debug("Credential ack ignored (rotation not pending): id={} deviceKey={}", ack.id(),
                    deviceKey);
        }
        return true;
    }

    /** 事务内：锁设备行，按设备 + id 找轮换，只改 PENDING。 */
    private Result applyLocked(String deviceKey, CredentialAck ack) {
        Device device = devices.selectOne(new LambdaQueryWrapper<Device>()
                .select(Device::getId)
                .eq(Device::getDeviceKey, deviceKey));
        if (device == null || devices.lockById(device.getId()) == null) {
            return Result.UNKNOWN;
        }
        CredentialRotation row = rotations.selectOne(new LambdaQueryWrapper<CredentialRotation>()
                .eq(CredentialRotation::getId, ack.id())
                .eq(CredentialRotation::getDeviceId, device.getId()));
        if (row == null) {
            return Result.UNKNOWN;
        }
        if (!CredentialRotation.PENDING.equals(row.getState())) {
            return Result.UNCHANGED;
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        if (ack.code() == 0) {
            return rotations.markAcked(row.getId(), ack.code(), ack.message(), now) == 1
                    ? Result.ACKED : Result.UNCHANGED;
        }
        if (rotations.markRejected(row.getId(), ack.code(), ack.message(), now) != 1) {
            return Result.UNCHANGED;
        }
        rotations.clearPendingIfRotation(device.getId(), row.getId());
        return Result.REJECTED;
    }

    private void evictQuietly(String deviceKey) {
        try {
            identityCache.evict(deviceKey);
        } catch (RuntimeException e) {
            // 缓存过时不会误放行：提升路径锁库复核，待生效列已清空时拒绝并清缓存
            log.warn("Failed to evict identity cache after credential rejection for {}: {}", deviceKey, e.toString());
        }
    }
}
