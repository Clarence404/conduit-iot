package dev.conduit.server.ota;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.ota.OtaMessage.Progress;
import dev.conduit.server.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;

/**
 * 设备 OTA 进度上报（{@code up/ota} 的 {@code progress}，V0.4-C spec 4.3）的处理：由流水线在本批属性写库并 ACK 之后逐条调用，
 * 租户取自身份缓存（可信），不信任消息内容。
 * <p>在该租户上下文的事务中按 deviceKey 找到设备，再按设备 + id 找升级（防止设备伪造他人的升级 id）。只改 NOTIFIED / IN_PROGRESS：
 * 非 FAILED 步骤 → IN_PROGRESS（写 step、progress_at，percent 取新旧较大者、不回退；同 step 的重复报文状态不变）；
 * FAILED → FAILED（写设备 code / message 与 finished_at）。已结束的升级（成功、失败、超时、取消）的进度不改字段、不进死信。
 * <p>状态更新是带源状态条件的乐观 UPDATE（同 A1 指令），最多 {@value #MAX_ATTEMPTS} 轮；不锁设备行（只改升级一行，不与
 * 「设备行 → 升级行」的锁顺序冲突）。不检查设备 / 租户是否停用：与凭据确认一致，退役与停用时进行中的升级已被取消，
 * 进度只会落在已结束的升级上、不改字段。
 * <p>数据库异常原样抛出：流水线按可恢复错误处理（不 ACK、不进死信，等认领重投）。日志只记升级 id、设备与步骤。
 */
@Component
public class OtaProgressHandler {

    private static final Logger log = LoggerFactory.getLogger(OtaProgressHandler.class);

    /** 乐观更新的最多轮数。 */
    static final int MAX_ATTEMPTS = 5;

    private final DeviceMapper devices;
    private final OtaUpgradeMapper upgrades;
    private final TransactionTemplate tx;
    private final Clock clock;

    public OtaProgressHandler(DeviceMapper devices, OtaUpgradeMapper upgrades, TransactionTemplate tx, Clock clock) {
        this.devices = devices;
        this.upgrades = upgrades;
        this.tx = tx;
        this.clock = clock;
    }

    /** 事务内的结论。 */
    private enum Result {
        /** 找不到该租户下的设备或该设备的升级。 */
        UNKNOWN,
        /** 升级已结束：不改字段。 */
        UNCHANGED,
        /** 推进为 IN_PROGRESS（或保持 IN_PROGRESS 并刷新进度）。 */
        PROGRESS,
        /** 改为 FAILED。 */
        FAILED
    }

    /**
     * 应用一条进度上报。
     *
     * @param tenantId  可信的租户 id（身份缓存）
     * @param deviceKey 设备 Key
     * @param p         已解析的进度
     * @return 找到属于该租户、该设备的升级返回 true（含已结束、不改字段的情形）；找不到返回 false（调用方进死信 UNKNOWN_UPGRADE）
     * @throws OptimisticLockingFailureException 连续 {@value #MAX_ATTEMPTS} 轮条件更新都落空（可恢复）
     * @throws org.springframework.dao.DataAccessException 数据库不可用等（可恢复，由流水线留待重投）
     */
    public boolean apply(long tenantId, String deviceKey, Progress p) {
        Result result = TenantContext.callAs(tenantId, () -> tx.execute(status -> applyIn(deviceKey, p)));
        switch (result) {
            case UNKNOWN -> {
                log.debug("OTA progress for unknown upgrade: id={} deviceKey={}", p.id(), deviceKey);
                return false;
            }
            case FAILED -> log.debug("OTA upgrade failed by device: id={} deviceKey={} code={}", p.id(), deviceKey,
                    p.code());
            case PROGRESS -> log.debug("OTA upgrade progress: id={} deviceKey={} step={} percent={}", p.id(), deviceKey,
                    p.step(), p.percent());
            case UNCHANGED -> log.debug("OTA progress ignored (upgrade finished): id={} deviceKey={}", p.id(),
                    deviceKey);
        }
        return true;
    }

    /** 事务内：按设备 + id 找升级，只改 NOTIFIED / IN_PROGRESS，条件更新落空时重读重试。 */
    private Result applyIn(String deviceKey, Progress p) {
        Device device = devices.selectOne(new LambdaQueryWrapper<Device>()
                .select(Device::getId)
                .eq(Device::getDeviceKey, deviceKey));
        if (device == null) {
            return Result.UNKNOWN;
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            OtaUpgrade row = upgrades.selectOne(new LambdaQueryWrapper<OtaUpgrade>()
                    .select(OtaUpgrade::getId, OtaUpgrade::getState)
                    .eq(OtaUpgrade::getId, p.id())
                    .eq(OtaUpgrade::getDeviceId, device.getId()));
            if (row == null) {
                return Result.UNKNOWN;
            }
            if (!OtaUpgrade.ACTIVE_STATES.contains(row.getState())) {
                return Result.UNCHANGED;
            }
            int n = p.failed()
                    ? upgrades.markFailed(row.getId(), row.getState(), p.percent(), p.code(), p.message(), now)
                    : upgrades.markProgress(row.getId(), row.getState(), p.step(), p.percent(), now);
            if (n == 1) {
                return p.failed() ? Result.FAILED : Result.PROGRESS;
            }
        }
        throw new OptimisticLockingFailureException("OTA upgrade " + p.id() + " kept changing while applying progress ("
                + MAX_ATTEMPTS + " attempts)");
    }
}
