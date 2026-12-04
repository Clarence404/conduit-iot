package dev.conduit.server.mqttauth;

import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.security.SecretHasher;
import dev.conduit.server.tenant.Tenant;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.CredentialPromotionMapper;
import dev.conduit.server.tenant.system.CredentialPromotionMapper.LockedDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;

/**
 * 待生效密钥提升（V0.4-B 在线轮换的完成点）：设备第一次用待生效密钥通过鉴权时，把它写为当前密钥、轮换记为 COMPLETED。
 * <p>身份缓存只是「可能匹配」的提示，<b>从不仅凭缓存放行</b>：在 {@code callAsSystem("credential-promote")} 的事务中
 * 按可信 tenant_id + deviceKey 锁设备行，复核轮换 id、库中待生效哈希与轮换未过期（{@code expires_at > now}，过期未清扫的待生效密钥等同错误口令）；缓存过时（轮换已取消 / 取代 / 过期，或别的连接
 * 刚提升）时按库中当前密钥重新判断。锁顺序设备行 → 轮换行。提交后清身份缓存，使下一次鉴权按新状态判断。
 * 数据库不可用时拒绝本次连接（设备按协议回退旧密钥，稍后再试），不在无法确认的情况下放行。
 */
@Component
public class CredentialPromotion {

    /** 提升结论。 */
    public enum Result {
        /** 本次完成提升，放行。 */
        PROMOTED,
        /** 库中当前密钥已是该口令（别的连接刚提升），放行。 */
        ALREADY_CURRENT,
        /** 库中既不是待生效密钥也不是当前密钥，拒绝。 */
        REJECTED,
        /** 数据库不可用，无法确认，拒绝。 */
        UNAVAILABLE
    }

    private static final Logger log = LoggerFactory.getLogger(CredentialPromotion.class);

    private final CredentialPromotionMapper mapper;
    private final SecretHasher hasher;
    private final DeviceIdentityCache cache;
    private final TransactionTemplate tx;
    private final Clock clock;

    public CredentialPromotion(CredentialPromotionMapper mapper, SecretHasher hasher, DeviceIdentityCache cache,
                               TransactionTemplate tx, Clock clock) {
        this.mapper = mapper;
        this.hasher = hasher;
        this.cache = cache;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * 对缓存显示「待生效密钥匹配」的连接做锁库复核与提升。
     *
     * @param cached   鉴权读到的身份（可能过时），提供可信的 tenantId、deviceKey 与轮换 id
     * @param password 连接口令（只用于比较，不记日志）
     * @return 提升结论；PROMOTED / ALREADY_CURRENT / REJECTED 在事务提交后都已清身份缓存；数据库异常或任何意外
     *         运行时异常一律 UNAVAILABLE（记 WARN，不抛出）
     */
    public Result promote(DeviceIdentity cached, String password) {
        Result result;
        try {
            result = TenantContext.callAsSystem("credential-promote",
                    () -> tx.execute(status -> promoteLocked(cached, password)));
        } catch (DataAccessException | TransactionException e) {
            log.warn("Credential promotion unavailable for device {} (rotation {}): {}", cached.deviceKey(),
                    cached.pendingRotationId(), NestedExceptionUtils.getMostSpecificCause(e).toString());
            return Result.UNAVAILABLE;
        } catch (RuntimeException e) {
            // 意外错误（含锁内复核的不变量被破坏）：事务已回滚，按无法确认拒绝，绝不让鉴权回调变成 500。
            // 只记异常类名，不记消息与堆栈，避免任何口令材料进入日志
            log.warn("Unexpected failure promoting credential for device {} (rotation {}), denying: {}",
                    cached.deviceKey(), cached.pendingRotationId(), e.getClass().getName());
            return Result.UNAVAILABLE;
        }
        try {
            cache.evict(cached.deviceKey());
        } catch (DataAccessException e) {
            log.warn("Failed to evict identity cache after credential promotion for {}: {}", cached.deviceKey(),
                    e.getMessage());
        }
        return result;
    }

    /** 事务内：锁设备行后按库中状态判断，必要时提升。 */
    private Result promoteLocked(DeviceIdentity cached, String password) {
        LockedDevice row = mapper.lockDevice(cached.tenantId(), cached.deviceKey());
        if (row == null || !Device.ENABLED.equals(row.status()) || Tenant.DISABLED.equals(row.tenantStatus())) {
            return Result.REJECTED;
        }
        String rotationId = cached.pendingRotationId();
        if (rotationId != null && rotationId.equals(row.pendingRotationId()) && row.pendingSecretHash() != null
                && hasher.matches(password, row.pendingSecretSalt(), row.pendingSecretHash())) {
            OffsetDateTime now = OffsetDateTime.now(clock);
            // 锁顺序：设备行已锁，再改轮换行
            if (mapper.completeRotation(cached.tenantId(), row.id(), rotationId, now) == 1) {
                if (mapper.promotePending(cached.tenantId(), row.id(), rotationId, now) != 1) {
                    // 设备行已锁且刚复核过轮换 id，不应发生；抛出使事务回滚
                    throw new IllegalStateException("pending secret changed under lock");
                }
                log.info("设备密钥轮换完成: rotation={}, device={}", rotationId, cached.deviceKey());
                return Result.PROMOTED;
            }
            // 轮换已不在进行中或已过期（清扫尚未处理）而设备行仍有待生效列：不提升，按当前密钥判断
            log.warn("Rotation {} of device {} is not active or expired although its pending secret is set, not promoting",
                    rotationId, cached.deviceKey());
        }
        if (hasher.matches(password, row.secretSalt(), row.secretHash())) {
            return Result.ALREADY_CURRENT;
        }
        return Result.REJECTED;
    }
}
