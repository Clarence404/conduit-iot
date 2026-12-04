package dev.conduit.server.ota;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.ota.OtaDtos.ActiveUpgradeView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 结束设备进行中的固件升级：被新升级取代、停用、退役共用（V0.4-C spec 4.1）；另提供设备视图用的批量查询
 * （{@link #findActive}）。在当前租户上下文中执行（Mapper 受租户过滤）。升级结束即令牌失效（下载只接受进行中的升级）。
 * <p>只依赖升级 Mapper，供 {@code DeviceService} 与 {@link OtaUpgradeService} 共用而不形成循环依赖。
 */
@Component
public class ActiveUpgrades {

    private static final Logger log = LoggerFactory.getLogger(ActiveUpgrades.class);

    /** 可由此结束的终态（SUCCEEDED 只由设备上报的目标版本写入）。 */
    private static final Set<String> END_STATES = Set.of(OtaUpgrade.CANCELLED, OtaUpgrade.FAILED, OtaUpgrade.TIMED_OUT);

    private final OtaUpgradeMapper upgrades;

    public ActiveUpgrades(OtaUpgradeMapper upgrades) {
        this.upgrades = upgrades;
    }

    /**
     * 把该设备 NOTIFIED / IN_PROGRESS 的升级改为 toState，写原因与 finished_at。没有进行中的升级、或条件 UPDATE 没有改到
     * 行（该升级恰好已被别处结束）时返回 empty。
     * <p><b>前置条件</b>：在事务内，且调用方已 {@code select … for update} 锁住设备行（锁顺序设备行 → 升级行；
     * 部分唯一索引保证每台设备至多一个进行中的升级）。
     *
     * @param toState CANCELLED、FAILED 或 TIMED_OUT
     * @param reason  原因码（REASON_*），可为 null
     * @return 本次确实结束的升级 id
     * @throws IllegalArgumentException toState 不是可由此结束的终态
     * @throws IllegalStateException    不在事务内
     */
    public Optional<String> end(long deviceId, String toState, String reason, OffsetDateTime at) {
        if (!END_STATES.contains(toState)) {
            throw new IllegalArgumentException("不能以此状态结束升级: " + toState);
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("结束升级必须在事务内并先锁设备行");
        }
        String id = upgrades.findActiveId(deviceId);
        if (id == null) {
            return Optional.empty();
        }
        if (upgrades.finishActive(id, toState, reason, at) == 0) {
            return Optional.empty();
        }
        log.debug("OTA upgrade {} of device {} ended as {} ({})", id, deviceId, toState, reason);
        return Optional.of(id);
    }

    /**
     * 批量查询设备进行中（NOTIFIED / IN_PROGRESS）的升级，一次查询（设备视图用）。在当前租户上下文中执行。
     *
     * @param deviceIds 设备 id；空集合不查库
     * @return 设备 id 到进行中升级摘要；没有进行中升级的设备不在其中
     */
    public Map<Long, ActiveUpgradeView> findActive(Collection<Long> deviceIds) {
        if (deviceIds == null || deviceIds.isEmpty()) {
            return Map.of();
        }
        List<OtaUpgrade> rows = upgrades.selectList(new LambdaQueryWrapper<OtaUpgrade>()
                .select(OtaUpgrade::getId, OtaUpgrade::getDeviceId, OtaUpgrade::getTargetVersion, OtaUpgrade::getState,
                        OtaUpgrade::getStep, OtaUpgrade::getPercent, OtaUpgrade::getExpiresAt)
                .in(OtaUpgrade::getDeviceId, deviceIds)
                .in(OtaUpgrade::getState, OtaUpgrade.ACTIVE_STATES));
        Map<Long, ActiveUpgradeView> result = new HashMap<>();
        if (rows != null) {
            for (OtaUpgrade u : rows) {
                result.put(u.getDeviceId(), new ActiveUpgradeView(u.getId(), u.getTargetVersion(), u.getState(),
                        u.getStep(), u.getPercent(), u.getExpiresAt()));
            }
        }
        return result;
    }
}
