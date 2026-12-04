package dev.conduit.server.ota;

import dev.conduit.server.ota.OtaUpgradeMapper.InformSuccess;
import dev.conduit.server.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 设备版本上报（{@code up/ota} 的 {@code inform}，V0.4-C spec 4.3）的<b>按批</b>处理：集中重连时每台设备都会发，不得逐条读写。
 * 流水线在本批属性写库并 ACK、逐条消息处理完之后，把本批全部合法 inform 一次交给 {@link #applyAll}。
 * <p>同一设备在批内取最后一条；按租户分组，每个租户在其租户上下文的一个事务中<b>恰好执行两条语句</b>（与设备数无关）：
 * <ol>
 *   <li>{@link OtaUpgradeMapper#updateFirmwareVersions}：只更新版本确实变化的设备（{@code firmware_version}、{@code firmware_changed_at}），
 *       同版本的重复 inform 不写库；</li>
 *   <li>{@link OtaUpgradeMapper#succeedByInform}：本批设备中目标版本等于上报版本的 NOTIFIED / IN_PROGRESS 升级，以及尚未被改写过的
 *       TIMED_OUT 升级改为 SUCCEEDED（TIMED_OUT 改写时置 {@code late_result}，各记一行 WARN——结果未知后到的成功，A1 原则）。</li>
 * </ol>
 * 单个租户超过 {@value #MAX_ITEMS_PER_STATEMENT} 台时按此分段（每段两条语句），避免超出 PostgreSQL 单条语句的参数个数上限。
 * <p>锁顺序：第一条语句只锁版本变化的设备行，第二条再锁升级行，与「设备行 → 升级行」一致；两个 worker 的设备集合交叠、加锁先后不同时
 * 可能死锁，PostgreSQL 回滚其中一个事务，异常为可恢复错误，由流水线留待重投（两条语句都是带条件的幂等更新，重做无副作用）。
 * <p>不检查设备 / 租户是否停用：与凭据确认一致，退役与停用时进行中的升级已被取消，停用设备上报的版本照常记录（只是事实记录）。
 * <p>可恢复错误（数据库不可用、死锁等）抛给调用方；已提交的租户不回滚，重投时两条语句幂等。
 */
@Component
public class OtaInformHandler {

    private static final Logger log = LoggerFactory.getLogger(OtaInformHandler.class);

    /** 每段最多设备数（每台 2 个参数，远低于 PostgreSQL 协议上限 65535）。 */
    static final int MAX_ITEMS_PER_STATEMENT = 10_000;

    /**
     * 一条已取得可信身份的 inform。
     *
     * @param tenantId  可信的租户 id（身份缓存）
     * @param deviceId  设备 id（身份缓存）
     * @param deviceKey 设备 Key（只用于日志）
     * @param version   上报的固件版本（已校验）
     */
    public record InformItem(long tenantId, long deviceId, String deviceKey, String version) {
    }

    private final OtaUpgradeMapper upgrades;
    private final TransactionTemplate tx;
    private final Clock clock;

    public OtaInformHandler(OtaUpgradeMapper upgrades, TransactionTemplate tx, Clock clock) {
        this.upgrades = upgrades;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * 按批应用 inform。空列表直接返回。
     *
     * @param items 本批的 inform（可含同一设备的多条，取最后一条）
     * @throws org.springframework.dao.DataAccessException 数据库不可用、死锁等（可恢复，调用方让这些投递留待重投）
     */
    public void applyAll(List<InformItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        // 同一设备取最后一条，再按租户分组；段内按设备 id 排序，降低并发 worker 之间加锁顺序不同的概率
        Map<Long, InformItem> latest = new LinkedHashMap<>();
        for (InformItem item : items) {
            latest.remove(item.deviceId());
            latest.put(item.deviceId(), item);
        }
        Map<Long, List<InformItem>> byTenant = new LinkedHashMap<>();
        for (InformItem item : latest.values()) {
            byTenant.computeIfAbsent(item.tenantId(), t -> new ArrayList<>()).add(item);
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        byTenant.forEach((tenantId, list) -> {
            list.sort(Comparator.comparingLong(InformItem::deviceId));
            for (int from = 0; from < list.size(); from += MAX_ITEMS_PER_STATEMENT) {
                applyTenant(tenantId, list.subList(from, Math.min(list.size(), from + MAX_ITEMS_PER_STATEMENT)), now);
            }
        });
    }

    /** 在租户上下文的一个事务中执行两条语句，提交后为被改写的 TIMED_OUT 记 WARN。 */
    private void applyTenant(long tenantId, List<InformItem> items, OffsetDateTime now) {
        List<InformSuccess> succeeded = TenantContext.callAs(tenantId, () -> tx.execute(status -> {
            int changed = upgrades.updateFirmwareVersions(items, now);
            List<InformSuccess> rows = upgrades.succeedByInform(items, now);
            log.debug("OTA inform batch: tenant={} devices={} versionChanged={} succeeded={}", tenantId, items.size(),
                    changed, rows.size());
            return rows;
        }));
        if (succeeded == null || succeeded.isEmpty()) {
            return;
        }
        Map<Long, String> keys = new LinkedHashMap<>();
        for (InformItem item : items) {
            keys.put(item.deviceId(), item.deviceKey());
        }
        for (InformSuccess row : succeeded) {
            if (row.lateResult()) {
                log.warn("OTA upgrade {} rewritten from TIMED_OUT to SUCCEEDED by late inform: deviceKey={}", row.id(),
                        keys.get(row.deviceId()));
            } else {
                log.debug("OTA upgrade succeeded: id={} deviceKey={}", row.id(), keys.get(row.deviceId()));
            }
        }
    }
}
