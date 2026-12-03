package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.node.IntNode;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.ShadowSweepMapper;
import dev.conduit.server.tenant.system.ShadowSweepMapper.DueShadow;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** 影子存储：版本单调（乱序 / 重复的确认与拒绝）、重发认领的互斥、退避查询与租户过滤。 */
class ShadowStoreIT extends IntegrationTestBase {

    @Autowired
    ShadowStore store;

    @Autowired
    ShadowSweepMapper sweep;

    @Autowired
    TransactionTemplate tx;

    private long deviceId(TestDevice d) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
    }

    /** 直接写库造一行影子：当前版本 version，已确认 acked。 */
    private long shadowRow(TestDevice d, long version, long acked) {
        long id = deviceId(d);
        jdbc.update("insert into device_shadow (tenant_id, device_id, version, acked_version) values (?, ?, ?, ?)",
                d.tenantId(), id, version, acked);
        return id;
    }

    private DeviceShadow load(TestDevice d) {
        return TenantContext.callAs(d.tenantId(), () -> store.find(deviceId(d))).orElseThrow();
    }

    @Test
    void lockOrCreateInsertsVersionZero() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        long id = deviceId(d);

        DeviceShadow created = TenantContext.callAs(d.tenantId(),
                () -> tx.execute(s -> store.lockOrCreate(d.tenantId(), id)));
        assertThat(created.getVersion()).isZero();
        assertThat(created.getAckedVersion()).isZero();
        assertThat(created.getDesired()).isEmpty();

        // 再次调用返回同一行，不重复插入
        TenantContext.runAs(d.tenantId(), () -> tx.executeWithoutResult(s -> store.lockOrCreate(d.tenantId(), id)));
        assertThat(jdbc.queryForObject("select count(*) from device_shadow where device_id = ?", Integer.class, id))
                .isEqualTo(1);
    }

    @Test
    void saveDesiredRoundTripsEntries() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        long id = deviceId(d);
        Map<String, DesiredEntry> desired = Map.of("limit", new DesiredEntry(IntNode.valueOf(80), 1700000000000L, "alice", 3));

        TenantContext.runAs(d.tenantId(), () -> tx.executeWithoutResult(s -> {
            store.lockOrCreate(d.tenantId(), id);
            store.saveDesired(id, desired, 3);
        }));

        DeviceShadow loaded = load(d);
        assertThat(loaded.getVersion()).isEqualTo(3);
        assertThat(loaded.getDesired()).containsOnlyKeys("limit");
        DesiredEntry e = loaded.getDesired().get("limit");
        assertThat(e.value().asInt()).isEqualTo(80);
        assertThat(e.updatedBy()).isEqualTo("alice");
        assertThat(e.updatedAt()).isEqualTo(1700000000000L);
        assertThat(e.version()).isEqualTo(3);
    }

    @Test
    void ackAdvancesAndClearsOlderReject() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        long id = shadowRow(d, 6, 0);
        Instant t = Instant.parse("2026-12-03T00:00:00Z");

        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyReject(d.tenantId(), id, 4, 3, "低于最小限值", "limit", t)))
                .isTrue();
        // 确认 3（低于拒绝版本 4）：推进 acked，但保留拒绝
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyAck(d.tenantId(), id, 3, t))).isTrue();
        DeviceShadow afterLow = load(d);
        assertThat(afterLow.getAckedVersion()).isEqualTo(3);
        assertThat(afterLow.getRejectedVersion()).isEqualTo(4);
        assertThat(afterLow.getRejectProperty()).isEqualTo("limit");

        // 确认 5（不低于拒绝版本 4）：清空拒绝
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyAck(d.tenantId(), id, 5, t))).isTrue();
        DeviceShadow afterHigh = load(d);
        assertThat(afterHigh.getAckedVersion()).isEqualTo(5);
        assertThat(afterHigh.getAckedAt()).isNotNull();
        assertThat(afterHigh.getRejectedVersion()).isNull();
        assertThat(afterHigh.getRejectCode()).isNull();
        assertThat(afterHigh.getRejectMessage()).isNull();
        assertThat(afterHigh.getRejectProperty()).isNull();
        assertThat(afterHigh.getRejectedAt()).isNull();
    }

    @Test
    void staleAckDoesNotRegress() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        long id = shadowRow(d, 8, 0);
        Instant t = Instant.parse("2026-12-03T00:00:00Z");

        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyAck(d.tenantId(), id, 5, t))).isTrue();
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyAck(d.tenantId(), id, 3, t.plusSeconds(5))))
                .isFalse();
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyAck(d.tenantId(), id, 5, t.plusSeconds(9))))
                .isFalse();

        DeviceShadow s = load(d);
        assertThat(s.getAckedVersion()).isEqualTo(5);
        assertThat(s.getAckedAt().toInstant()).isEqualTo(t);
        // 确认版本大于当前版本（伪造）不推进
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyAck(d.tenantId(), id, 9, t))).isFalse();
        assertThat(load(d).getAckedVersion()).isEqualTo(5);
    }

    @Test
    void rejectOnlyAboveAcked() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        long id = shadowRow(d, 7, 5);
        Instant t = Instant.parse("2026-12-03T00:00:00Z");

        // 版本不高于已确认版本的拒绝不记录
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyReject(d.tenantId(), id, 5, 3, "x", null, t)))
                .isFalse();
        assertThat(load(d).getRejectedVersion()).isNull();

        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyReject(d.tenantId(), id, 6, 3, "低", "limit", t)))
                .isTrue();
        // 较旧（4 < 6，且 4 <= acked 5）的拒绝晚到，不覆盖
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyReject(d.tenantId(), id, 4, 9, "旧", null, t)))
                .isFalse();
        // 同内容重复拒绝不改行；更高版本的拒绝覆盖
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyReject(d.tenantId(), id, 6, 3, "低", "limit", t)))
                .isFalse();
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyReject(d.tenantId(), id, 7, 4, "高", null, t)))
                .isTrue();

        DeviceShadow s = load(d);
        assertThat(s.getRejectedVersion()).isEqualTo(7);
        assertThat(s.getRejectCode()).isEqualTo(4);
        assertThat(s.getRejectMessage()).isEqualTo("高");
        assertThat(s.getRejectProperty()).isNull();
        // 拒绝版本超过当前版本（伪造）不记录
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyReject(d.tenantId(), id, 8, 1, "x", null, t)))
                .isFalse();
    }

    @Test
    void bareRejectWithoutMessageOrPropertyIsStoredOnceIdempotently() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        long id = shadowRow(d, 7, 0);
        Instant t = Instant.parse("2026-12-03T00:00:00Z");

        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyReject(d.tenantId(), id, 6, 3, null, null, t)))
                .isTrue();
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.applyReject(d.tenantId(), id, 6, 3, null, null, t)))
                .isFalse();
        DeviceShadow s = load(d);
        assertThat(s.getRejectedVersion()).isEqualTo(6);
        assertThat(s.getRejectCode()).isEqualTo(3);
        assertThat(s.getRejectMessage()).isNull();
        assertThat(s.getRejectProperty()).isNull();
    }

    @Test
    void markSentIsClaimedOncePerRound() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        long id = shadowRow(d, 2, 0);
        Instant now = Instant.parse("2026-12-03T00:00:00Z");
        Instant threshold = now.minusSeconds(30);

        // 新版本首次下发：次数归 1
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.markSent(id, 2, now, threshold))).isTrue();
        DeviceShadow first = load(d);
        assertThat(first.getSendAttempts()).isEqualTo(1);
        assertThat(first.getLastSentVersion()).isEqualTo(2);

        // 两个并发调用方以同一阈值认领同一版本：恰好一个成功，次数 +1
        Instant later = now.plusSeconds(60);
        Instant laterThreshold = later.minusSeconds(30);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> results = List.of(
                    pool.submit(() -> claim(d, id, go, later, laterThreshold)),
                    pool.submit(() -> claim(d, id, go, later, laterThreshold)));
            go.countDown();
            long wins = 0;
            for (Future<Boolean> f : results) {
                if (f.get()) {
                    wins++;
                }
            }
            assertThat(wins).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(load(d).getSendAttempts()).isEqualTo(2);

        // 版本已变：旧版本的认领失败；新版本认领成功且次数归 1
        jdbc.update("update device_shadow set version = 3 where device_id = ?", id);
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.markSent(id, 2, later.plusSeconds(100), later)))
                .isFalse();
        assertThat(TenantContext.callAs(d.tenantId(), () -> store.markSent(id, 3, later.plusSeconds(100), later)))
                .isTrue();
        assertThat(load(d).getSendAttempts()).isEqualTo(1);
    }

    private boolean claim(TestDevice d, long id, CountDownLatch go, Instant at, Instant threshold)
            throws InterruptedException {
        go.await();
        return TenantContext.callAs(d.tenantId(), () -> store.markSent(id, 2, at, threshold));
    }

    @Test
    void findDueRespectsBackoffAndRejection() {
        long tenant = createTenant("sh-");
        TestDevice fresh = createDevice(tenant, "ENABLED");        // 从未下发
        TestDevice a1 = createDevice(tenant, "ENABLED");           // attempts 1：30 秒
        TestDevice a3 = createDevice(tenant, "ENABLED");           // attempts 3：120 秒
        TestDevice a9 = createDevice(tenant, "ENABLED");           // attempts 9：封顶 600 秒
        TestDevice rejected = createDevice(tenant, "ENABLED");     // 已拒绝当前版本
        TestDevice acked = createDevice(tenant, "ENABLED");        // 已确认
        Instant now = Instant.parse("2026-12-03T12:00:00Z");

        for (TestDevice d : List.of(fresh, a1, a3, a9, rejected)) {
            shadowRow(d, 4, 0);
        }
        shadowRow(acked, 4, 4);
        setSent(a1, 1, now.minusSeconds(29));
        setSent(a3, 3, now.minusSeconds(119));
        setSent(a9, 9, now.minusSeconds(599));
        setSent(rejected, 1, now.minusSeconds(3000));
        jdbc.update("update device_shadow set rejected_version = 4, reject_code = 1 where device_id = ?",
                deviceId(rejected));

        assertThat(dueKeys(now, tenant)).containsExactly(fresh.deviceKey());

        // 再过 1 秒：1 次与 3 次、9 次分别到期（9 次封顶 600 秒，而不是 30 * 2^8）
        Instant later = now.plusSeconds(1);
        assertThat(dueKeys(later, tenant)).containsExactlyInAnyOrder(fresh.deviceKey(), a1.deviceKey(),
                a3.deviceKey(), a9.deviceKey());
        // 拒绝的是更低版本时仍会下发
        jdbc.update("update device_shadow set rejected_version = 3 where device_id = ?", deviceId(rejected));
        assertThat(dueKeys(later, tenant)).contains(rejected.deviceKey());

        DueShadow row = dueRows(later, tenant).stream().filter(r -> r.deviceKey().equals(a3.deviceKey()))
                .findFirst().orElseThrow();
        assertThat(row.tenantId()).isEqualTo(tenant);
        assertThat(row.productKey()).isEqualTo(a3.productKey());
        assertThat(row.version()).isEqualTo(4);
        assertThat(row.sendAttempts()).isEqualTo(3);
    }

    private void setSent(TestDevice d, int attempts, Instant at) {
        jdbc.update("update device_shadow set send_attempts = ?, last_sent_version = version, last_sent_at = ? "
                + "where device_id = ?", attempts, java.sql.Timestamp.from(at), deviceId(d));
    }

    private List<DueShadow> dueRows(Instant now, long tenant) {
        return TenantContext.callAsSystem("test", () -> sweep.findDue(now, 30, 600, 0L, 500)).stream()
                .filter(r -> r.tenantId() == tenant).toList();
    }

    private List<String> dueKeys(Instant now, long tenant) {
        return dueRows(now, tenant).stream().map(DueShadow::deviceKey).toList();
    }

    @Test
    void tenantFilterHidesOtherTenantsShadow() {
        TestDevice mine = createDevice(createTenant("sh-a-"), "ENABLED");
        TestDevice theirs = createDevice(createTenant("sh-b-"), "ENABLED");
        long theirId = shadowRow(theirs, 1, 0);
        shadowRow(mine, 1, 0);

        assertThat(TenantContext.callAs(mine.tenantId(), () -> store.find(theirId))).isEmpty();
        assertThat(TenantContext.callAs(mine.tenantId(), () -> store.find(deviceId(mine)))).isPresent();
        // 他租户的影子不能被确认
        assertThat(TenantContext.callAs(mine.tenantId(),
                () -> store.applyAck(mine.tenantId(), theirId, 1, Instant.now()))).isFalse();
        assertThat(load(theirs).getAckedVersion()).isZero();
    }
}
