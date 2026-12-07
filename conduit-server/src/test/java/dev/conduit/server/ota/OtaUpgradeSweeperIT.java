package dev.conduit.server.ota;

import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.system.OtaSweepMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 升级超时清扫（V0.4-C spec 4.3）：NOTIFIED 超过确认超时 → TIMED_OUT(NO_ACK)；NOTIFIED / IN_PROGRESS 已过有效期 →
 * TIMED_OUT(NO_RESULT)；两个清扫实例并行时每条只改一次；保留期清理只删旧的终态记录；过期暂存固件包被删、未过期与正式包保留。每个用例用新建的清扫实例直接调用
 * runOnce（后台线程已停）。
 */
class OtaUpgradeSweeperIT extends IntegrationTestBase {

    @Autowired
    OtaSweepMapper mapper;

    @Autowired
    OtaProperties props;

    @Autowired
    Clock clock;

    @Autowired
    OtaUpgradeSweeper sweeper;

    @BeforeEach
    void stopBackground() {
        sweeper.stop();
    }

    @AfterEach
    void restartBackground() {
        sweeper.start();
    }

    private OtaUpgradeSweeper newSweeper() {
        return new OtaUpgradeSweeper(mapper, props, clock);
    }

    private long deviceId(TestDevice d) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
    }

    /** 直接写库预置一次升级：给定状态、创建 / 通知时刻与有效期；终态的 finished_at 取创建时刻。 */
    private String upgrade(TestDevice d, String state, Instant createdAt, Instant expiresAt) {
        String id = "u-" + unique("S").toUpperCase();
        jdbc.update("""
                insert into device_ota_upgrade (id, tenant_id, device_id, target_version, state, token_hash,
                                                created_by_name, created_at, notified_at, expires_at, finished_at)
                values (?, ?, ?, '1.2.0', ?, repeat('0', 64), '测试员', ?, ?, ?, ?)
                """, id, d.tenantId(), deviceId(d), state, Timestamp.from(createdAt), Timestamp.from(createdAt),
                Timestamp.from(expiresAt), OtaUpgrade.ACTIVE_STATES.contains(state) ? null : Timestamp.from(createdAt));
        return id;
    }

    private Map<String, Object> row(String id) {
        return jdbc.queryForMap("select state, reason, finished_at from device_ota_upgrade where id = ?", id);
    }

    private boolean exists(String id) {
        return jdbc.queryForObject("select count(*) from device_ota_upgrade where id = ?", Integer.class, id) == 1;
    }

    private TestDevice newDevice() {
        return createDevice(defaultTenantId(), "ENABLED");
    }

    @Test
    void notifiedPastAckTimeoutTimesOutNoAck() {
        Instant now = Instant.now();
        String stale = upgrade(newDevice(), "NOTIFIED", now.minusSeconds(180), now.plusSeconds(3_600));
        String fresh = upgrade(newDevice(), "NOTIFIED", now.minusSeconds(10), now.plusSeconds(3_600));
        // IN_PROGRESS 已有进度：不看确认超时，只以有效期为限
        String inProgress = upgrade(newDevice(), "IN_PROGRESS", now.minusSeconds(600), now.plusSeconds(3_600));

        OtaUpgradeSweeper.Result result = newSweeper().runOnce();

        assertThat(result.noAck()).isGreaterThanOrEqualTo(1);
        assertThat(row(stale)).containsEntry("state", "TIMED_OUT").containsEntry("reason", "NO_ACK");
        assertThat(row(stale).get("finished_at")).isNotNull();
        assertThat(row(fresh)).containsEntry("state", "NOTIFIED");
        assertThat(row(inProgress)).containsEntry("state", "IN_PROGRESS");
    }

    @Test
    void inProgressPastExpiryTimesOutNoResult() {
        Instant now = Instant.now();
        String expired = upgrade(newDevice(), "IN_PROGRESS", now.minusSeconds(7_200), now.minusSeconds(60));
        String valid = upgrade(newDevice(), "IN_PROGRESS", now.minusSeconds(7_200), now.plusSeconds(600));

        OtaUpgradeSweeper.Result result = newSweeper().runOnce();

        assertThat(result.noResult()).isGreaterThanOrEqualTo(1);
        assertThat(row(expired)).containsEntry("state", "TIMED_OUT").containsEntry("reason", "NO_RESULT");
        assertThat(row(expired).get("finished_at")).isNotNull();
        assertThat(row(valid)).containsEntry("state", "IN_PROGRESS");
    }

    @Test
    void twoSweepersTimeOutOnce() throws Exception {
        // 先清掉其他用例遗留的到期升级，使本轮的到期集合只有下面这些
        newSweeper().runOnce();
        Instant start = Instant.now();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            ids.add(i % 2 == 0
                    ? upgrade(newDevice(), "NOTIFIED", start.minusSeconds(600), start.plusSeconds(3_600))
                    : upgrade(newDevice(), "IN_PROGRESS", start.minusSeconds(7_200), start.minusSeconds(60)));
        }
        OtaUpgradeSweeper a = newSweeper();
        OtaUpgradeSweeper b = newSweeper();
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<OtaUpgradeSweeper.Result> ra = CompletableFuture.supplyAsync(() -> {
            await(go);
            return a.runOnce();
        });
        CompletableFuture<OtaUpgradeSweeper.Result> rb = CompletableFuture.supplyAsync(() -> {
            await(go);
            return b.runOnce();
        });
        go.countDown();
        OtaUpgradeSweeper.Result x = ra.get(30, TimeUnit.SECONDS);
        OtaUpgradeSweeper.Result y = rb.get(30, TimeUnit.SECONDS);
        int total = x.noAck() + x.noResult() + y.noAck() + y.noResult();

        for (int i = 0; i < ids.size(); i++) {
            assertThat(row(ids.get(i))).as(ids.get(i)).containsEntry("state", "TIMED_OUT")
                    .containsEntry("reason", i % 2 == 0 ? "NO_ACK" : "NO_RESULT");
        }
        // 每条只被一个实例改动：两边的改动数之和等于本轮实际变为 TIMED_OUT 的条数
        Integer changed = jdbc.queryForObject("select count(*) from device_ota_upgrade "
                        + "where state = 'TIMED_OUT' and finished_at >= ? and reason in ('NO_ACK', 'NO_RESULT')",
                Integer.class, Timestamp.from(start));
        assertThat(total).isEqualTo(changed).isGreaterThanOrEqualTo(ids.size());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void purgesOldTerminalRecords() {
        Instant now = Instant.now();
        TestDevice device = newDevice();
        String oldSucceeded = upgrade(device, "SUCCEEDED", now.minusSeconds(91L * 86_400), now.minusSeconds(90L * 86_400));
        String oldTimedOut = upgrade(device, "TIMED_OUT", now.minusSeconds(92L * 86_400), now.minusSeconds(91L * 86_400));
        String recent = upgrade(device, "CANCELLED", now.minusSeconds(89L * 86_400), now.minusSeconds(88L * 86_400));
        // 进行中的不删（即使创建很早；有效期未到）
        String oldActive = upgrade(device, "IN_PROGRESS", now.minusSeconds(91L * 86_400), now.plusSeconds(3_600));

        OtaUpgradeSweeper fresh = newSweeper();
        OtaUpgradeSweeper.Result first = fresh.runOnce();

        assertThat(first.purged()).isGreaterThanOrEqualTo(2);
        assertThat(exists(oldSucceeded)).isFalse();
        assertThat(exists(oldTimedOut)).isFalse();
        assertThat(exists(recent)).isTrue();
        assertThat(exists(oldActive)).isTrue();
        // 每天一次：同一实例紧接着的下一轮不再清理
        assertThat(fresh.runOnce().purged()).isZero();
    }

    /** 直接写库预置一个固件包（带一块内容）：给定状态与创建时刻；暂存包无版本。 */
    private long pkg(TestDevice d, String state, Instant createdAt) {
        Long id = jdbc.queryForObject("""
                insert into ota_package (tenant_id, product_id, version, file_name, size_bytes, sha256, state, created_at)
                select tenant_id, product_id, ?, 'fw.bin', 1, repeat('a', 64), ?, ? from device where device_key = ?
                returning id
                """, Long.class, "READY".equals(state) ? unique("v") : null,
                state, Timestamp.from(createdAt), d.deviceKey());
        jdbc.update("insert into ota_package_chunk (tenant_id, package_id, seq, data) values (?, ?, 0, ?)",
                d.tenantId(), id, new byte[]{1});
        return id;
    }

    private boolean pkgExists(long id) {
        return jdbc.queryForObject("select count(*) from ota_package where id = ?", Integer.class, id) == 1;
    }

    @Test
    void purgesExpiredStagingOnly() {
        Instant now = Instant.now();
        TestDevice device = newDevice();
        long expired = pkg(device, "STAGED", now.minusSeconds(25L * 3_600));
        long fresh = pkg(device, "STAGED", now.minusSeconds(23L * 3_600));
        long oldReady = pkg(device, "READY", now.minusSeconds(30L * 86_400));

        OtaUpgradeSweeper.Result result = newSweeper().runOnce();

        assertThat(result.stagingPurged()).isGreaterThanOrEqualTo(1);
        assertThat(pkgExists(expired)).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from ota_package_chunk where package_id = ?", Integer.class,
                expired)).isZero();
        assertThat(pkgExists(fresh)).isTrue();
        assertThat(pkgExists(oldReady)).isTrue();
    }
}
