package dev.conduit.server.credential;

import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.mqttauth.MqttAuthService;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.system.CredentialSweepMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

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
 * 凭据轮换过期清扫（V0.4-B spec 4.5）：PENDING 超过确认超时 → EXPIRED(NO_ACK)，ACKED 超过有效期 → EXPIRED(NO_RECONNECT)，
 * 清空仍属于该轮换的待生效列并清身份缓存（过期的新密钥立即不能鉴权）；两个清扫实例并行时每条只过期一次；
 * 保留期清理只删旧的终态记录。每个用例用新建的清扫实例直接调用 runOnce（后台线程已停）。
 */
class CredentialRotationSweeperIT extends IntegrationTestBase {

    @Autowired
    CredentialSweepMapper mapper;

    @Autowired
    DeviceIdentityCache cache;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    CredentialProperties props;

    @Autowired
    Clock clock;

    @Autowired
    MqttAuthService mqttAuth;

    @Autowired
    CredentialRotationSweeper sweeper;

    @BeforeEach
    void stopBackground() {
        sweeper.stop();
    }

    @AfterEach
    void restartBackground() {
        sweeper.start();
    }

    private CredentialRotationSweeper newSweeper() {
        return new CredentialRotationSweeper(mapper, cache, tx, props, clock);
    }

    private long deviceId(TestDevice d) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
    }

    /**
     * 直接写库预置一次轮换：给定状态、创建时间与有效期；进行中的同时写设备待生效列。返回 {轮换 id, 新密钥明文}。
     */
    private String[] rotation(TestDevice d, String state, Instant createdAt, Instant expiresAt) {
        String id = "r-" + unique("S").toUpperCase();
        String secret = "new-" + unique("s");
        String salt = secretHasher.newSalt();
        jdbc.update("insert into device_credential_rotation (id, tenant_id, device_id, state, created_by_name, "
                        + "created_at, acked_at, expires_at, completed_at) values (?, ?, ?, ?, '测试员', ?, ?, ?, ?)",
                id, d.tenantId(), deviceId(d), state, Timestamp.from(createdAt),
                "ACKED".equals(state) ? Timestamp.from(createdAt) : null, Timestamp.from(expiresAt),
                CredentialRotation.ACTIVE_STATES.contains(state) ? null : Timestamp.from(createdAt));
        if (CredentialRotation.ACTIVE_STATES.contains(state)) {
            jdbc.update("update device set pending_secret_hash = ?, pending_secret_salt = ?, pending_rotation_id = ? "
                    + "where id = ?", secretHasher.hash(secret, salt), salt, id, deviceId(d));
        }
        return new String[]{id, secret};
    }

    private Map<String, Object> row(String id) {
        return jdbc.queryForMap("select state, reason, completed_at from device_credential_rotation where id = ?", id);
    }

    private boolean exists(String id) {
        return jdbc.queryForObject("select count(*) from device_credential_rotation where id = ?", Integer.class, id) == 1;
    }

    private Object pendingRotationId(TestDevice d) {
        return jdbc.queryForObject("select pending_rotation_id from device where device_key = ?", String.class,
                d.deviceKey());
    }

    private boolean connect(TestDevice d, String password) {
        return mqttAuth.authenticate(d.deviceKey(), d.deviceKey(), password).allow();
    }

    @Test
    void pendingPastAckTimeoutExpiresNoAck() {
        Instant now = Instant.now();
        TestDevice stale = createDevice(defaultTenantId(), "ENABLED");
        TestDevice fresh = createDevice(defaultTenantId(), "ENABLED");
        String[] old = rotation(stale, "PENDING", now.minusSeconds(180), now.plusSeconds(86_400));
        String[] recent = rotation(fresh, "PENDING", now.minusSeconds(10), now.plusSeconds(86_400));

        CredentialRotationSweeper.Result result = newSweeper().runOnce();

        assertThat(result.expired()).isGreaterThanOrEqualTo(1);
        assertThat(row(old[0])).containsEntry("state", "EXPIRED").containsEntry("reason", "NO_ACK");
        assertThat(row(old[0]).get("completed_at")).isNotNull();
        assertThat(pendingRotationId(stale)).isNull();
        assertThat(row(recent[0])).containsEntry("state", "PENDING");
        assertThat(pendingRotationId(fresh)).isEqualTo(recent[0]);
    }

    @Test
    void ackedPastExpiryExpiresNoReconnect() {
        Instant now = Instant.now();
        TestDevice expired = createDevice(defaultTenantId(), "ENABLED");
        TestDevice valid = createDevice(defaultTenantId(), "ENABLED");
        String[] gone = rotation(expired, "ACKED", now.minusSeconds(7_200), now.minusSeconds(60));
        // ACKED 之后只以有效期为限，不看确认超时
        String[] kept = rotation(valid, "ACKED", now.minusSeconds(600), now.plusSeconds(3_600));

        newSweeper().runOnce();

        assertThat(row(gone[0])).containsEntry("state", "EXPIRED").containsEntry("reason", "NO_RECONNECT");
        assertThat(pendingRotationId(expired)).isNull();
        assertThat(row(kept[0])).containsEntry("state", "ACKED");
        assertThat(pendingRotationId(valid)).isEqualTo(kept[0]);
    }

    @Test
    void expiredPendingSecretNoLongerAuthenticates() {
        Instant now = Instant.now();
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        String[] r = rotation(device, "ACKED", now.minusSeconds(7_200), now.minusSeconds(1));
        // 先让身份缓存带上待生效密钥的校验值：清扫后必须被清掉，不能凭缓存放行
        assertThat(connect(device, device.secret())).isTrue();

        newSweeper().runOnce();

        assertThat(row(r[0])).containsEntry("state", "EXPIRED");
        assertThat(connect(device, r[1])).isFalse();
        assertThat(connect(device, device.secret())).isTrue();
    }

    @Test
    void pendingSecretOfNewerRotationIsKept() {
        // 设备行上的待生效列不属于被过期的轮换（数据不一致的残留）：只改轮换状态，不清别人的待生效列
        Instant now = Instant.now();
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        String older = "r-" + unique("O").toUpperCase();
        jdbc.update("insert into device_credential_rotation (id, tenant_id, device_id, state, created_by_name, "
                        + "created_at, expires_at) values (?, ?, ?, 'PENDING', '测试员', ?, ?)",
                older, device.tenantId(), deviceId(device), Timestamp.from(now.minusSeconds(300)),
                Timestamp.from(now.plusSeconds(86_400)));
        String foreign = "r-" + unique("F").toUpperCase();
        String salt = secretHasher.newSalt();
        jdbc.update("update device set pending_secret_hash = ?, pending_secret_salt = ?, pending_rotation_id = ? "
                + "where id = ?", secretHasher.hash("x", salt), salt, foreign, deviceId(device));

        newSweeper().runOnce();

        assertThat(row(older)).containsEntry("state", "EXPIRED").containsEntry("reason", "NO_ACK");
        assertThat(pendingRotationId(device)).isEqualTo(foreign);
    }

    @Test
    void twoSweepersExpireOnce() throws Exception {
        // 先清掉其他用例遗留的到期轮换，使本轮的到期集合只有下面这些
        newSweeper().runOnce();
        Instant start = Instant.now();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            TestDevice d = createDevice(defaultTenantId(), "ENABLED");
            ids.add(rotation(d, i % 2 == 0 ? "PENDING" : "ACKED", start.minusSeconds(7_200),
                    i % 2 == 0 ? start.plusSeconds(86_400) : start.minusSeconds(60))[0]);
        }
        CredentialRotationSweeper a = newSweeper();
        CredentialRotationSweeper b = newSweeper();
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<CredentialRotationSweeper.Result> ra = CompletableFuture.supplyAsync(() -> {
            await(go);
            return a.runOnce();
        });
        CompletableFuture<CredentialRotationSweeper.Result> rb = CompletableFuture.supplyAsync(() -> {
            await(go);
            return b.runOnce();
        });
        go.countDown();
        int total = ra.get(30, TimeUnit.SECONDS).expired() + rb.get(30, TimeUnit.SECONDS).expired();

        for (String id : ids) {
            assertThat(row(id).get("state")).as(id).isEqualTo("EXPIRED");
        }
        // 每条只被一个实例改动：两边的改动数之和等于本轮实际变为 EXPIRED 的条数
        Integer changed = jdbc.queryForObject("select count(*) from device_credential_rotation "
                + "where state = 'EXPIRED' and completed_at >= ? and reason in ('NO_ACK', 'NO_RECONNECT')",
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
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        String oldTerminal = rotation(device, "COMPLETED", now.minusSeconds(91L * 86_400), now.minusSeconds(90L * 86_400))[0];
        String recentTerminal = rotation(device, "CANCELLED", now.minusSeconds(89L * 86_400), now.minusSeconds(88L * 86_400))[0];
        // 进行中的不删（即使创建很早；ACKED 且有效期未到）
        String oldActive = rotation(device, "ACKED", now.minusSeconds(91L * 86_400), now.plusSeconds(3_600))[0];

        CredentialRotationSweeper fresh = newSweeper();
        CredentialRotationSweeper.Result first = fresh.runOnce();

        assertThat(first.purged()).isGreaterThanOrEqualTo(1);
        assertThat(exists(oldTerminal)).isFalse();
        assertThat(exists(recentTerminal)).isTrue();
        assertThat(exists(oldActive)).isTrue();
        // 每天一次：同一实例紧接着的下一轮不再清理
        assertThat(fresh.runOnce().purged()).isZero();
    }
}
