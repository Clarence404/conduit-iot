package dev.conduit.server.mqttauth;

import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.system.CredentialPromotionMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 待生效密钥提升的集成测试（真实 PostgreSQL + Redis）：用 SQL 直接写设备的待生效列与轮换记录，
 * 经 {@link MqttAuthService} 鉴权，验证提升、并发第二条连接、缓存过时与「从不仅凭缓存放行」。
 */
@ExtendWith(OutputCaptureExtension.class)
class CredentialPromotionIT extends IntegrationTestBase {

    @Autowired
    MqttAuthService auth;

    @Autowired
    CredentialPromotion promotion;

    @Autowired
    DeviceIdentityLookup lookup;

    @Autowired
    DeviceIdentityCache cache;

    @Autowired
    MeterRegistry meters;

    @Autowired
    TransactionTemplate tx;

    /** 一次轮换的测试数据：新密钥明文、盐与轮换 id。 */
    private record Rotation(String id, String secret, String salt) {
    }

    private Rotation startRotation(TestDevice device, String state) {
        Rotation r = new Rotation(unique("r-"), "new-" + unique("s"), secretHasher.newSalt());
        long deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class,
                device.deviceKey());
        jdbc.update("insert into device_credential_rotation (id, tenant_id, device_id, state, created_by_name, "
                        + "acked_at, expires_at) values (?, ?, ?, ?, '测试员', ?, now() + interval '1 day')",
                r.id(), device.tenantId(), deviceId, state, "ACKED".equals(state) ? OffsetDateTime.now() : null);
        jdbc.update("update device set pending_secret_hash = ?, pending_secret_salt = ?, pending_rotation_id = ? "
                + "where id = ?", secretHasher.hash(r.secret(), r.salt()), r.salt(), r.id(), deviceId);
        cache.evict(device.deviceKey());
        return r;
    }

    private boolean connect(TestDevice device, String password) {
        return auth.authenticate(device.deviceKey(), device.deviceKey(), password).allow();
    }

    private double count(String result, String reason) {
        return meters.get("conduit.mqtt.auth").tag("result", result).tag("reason", reason).counter().count();
    }

    private Map<String, Object> rotationRow(String id) {
        return jdbc.queryForMap("select state, completed_at from device_credential_rotation where id = ?", id);
    }

    private Map<String, Object> deviceRow(TestDevice device) {
        return jdbc.queryForMap("select secret_hash, secret_salt, pending_secret_hash, pending_secret_salt, "
                + "pending_rotation_id, secret_updated_at from device where device_key = ?", device.deviceKey());
    }

    @Test
    void promotesAndCompletesRotation(CapturedOutput output) {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        Rotation r = startRotation(device, "ACKED");
        Object updatedBefore = deviceRow(device).get("secret_updated_at");
        double pendingBefore = count("allow", "device_pending_secret");
        double wrongBefore = count("deny", "wrong_secret");

        assertThat(connect(device, r.secret())).isTrue();

        Map<String, Object> row = deviceRow(device);
        assertThat(row.get("secret_hash")).isEqualTo(secretHasher.hash(r.secret(), r.salt()));
        assertThat(row.get("secret_salt")).isEqualTo(r.salt());
        assertThat(row.get("pending_secret_hash")).isNull();
        assertThat(row.get("pending_secret_salt")).isNull();
        assertThat(row.get("pending_rotation_id")).isNull();
        assertThat(((java.sql.Timestamp) row.get("secret_updated_at")).toInstant())
                .isAfter(((java.sql.Timestamp) updatedBefore).toInstant());
        assertThat(rotationRow(r.id())).containsEntry("state", "COMPLETED");
        assertThat(rotationRow(r.id()).get("completed_at")).isNotNull();
        assertThat(count("allow", "device_pending_secret") - pendingBefore).isEqualTo(1);

        // 缓存已清，下次以新密钥为当前密钥；旧密钥失效
        assertThat(connect(device, device.secret())).isFalse();
        assertThat(count("deny", "wrong_secret") - wrongBefore).isEqualTo(1);
        assertThat(connect(device, r.secret())).isTrue();
        assertThat(count("allow", "device_pending_secret") - pendingBefore).isEqualTo(1);

        // 日志只有轮换 id 与设备，不含口令、哈希与校验值
        assertThat(output).contains("系统模式: credential-promote").contains(r.id())
                .doesNotContain(r.secret())
                .doesNotContain(secretHasher.hash(r.secret(), r.salt()))
                .doesNotContain(secretHasher.verifier(secretHasher.hash(r.secret(), r.salt())));
    }

    @Test
    void promotesFromPendingWithoutAck() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        Rotation r = startRotation(device, "PENDING");

        assertThat(connect(device, r.secret())).isTrue();

        assertThat(rotationRow(r.id())).containsEntry("state", "COMPLETED");
        assertThat(deviceRow(device).get("pending_rotation_id")).isNull();
    }

    @Test
    void currentSecretStillWorksDuringRotation() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        Rotation r = startRotation(device, "ACKED");

        assertThat(connect(device, device.secret())).isTrue();

        assertThat(rotationRow(r.id())).containsEntry("state", "ACKED");
        assertThat(deviceRow(device).get("pending_rotation_id")).isEqualTo(r.id());
    }

    @Test
    void secondConnectionAfterPromotionIsAllowed() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        Rotation r = startRotation(device, "ACKED");
        DeviceIdentity stale = lookup.findForMqtt(device.deviceKey()).orElseThrow();
        assertThat(stale.hasPending()).isTrue();

        assertThat(promotion.promote(stale, r.secret())).isEqualTo(CredentialPromotion.Result.PROMOTED);
        Object completedAt = rotationRow(r.id()).get("completed_at");

        // 第二条连接读到的是提升前的缓存：锁库后发现已提升，按库中当前密钥放行，轮换只完成一次
        cache.put(stale);
        double pendingBefore = count("allow", "device_pending_secret");
        assertThat(connect(device, r.secret())).isTrue();
        assertThat(count("allow", "device_pending_secret") - pendingBefore).isEqualTo(1);
        assertThat(promotion.promote(stale, r.secret())).isEqualTo(CredentialPromotion.Result.ALREADY_CURRENT);
        assertThat(rotationRow(r.id())).containsEntry("state", "COMPLETED").containsEntry("completed_at", completedAt);
        assertThat(redis.hasKey(DeviceIdentityCache.key(device.deviceKey()))).isFalse();
    }

    @Test
    void staleCacheAfterCancelIsRejected() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        Rotation r = startRotation(device, "ACKED");
        lookup.findForMqtt(device.deviceKey()).orElseThrow();
        // 模拟取消已提交、清缓存尚未发生
        jdbc.update("update device set pending_secret_hash = null, pending_secret_salt = null, "
                + "pending_rotation_id = null where device_key = ?", device.deviceKey());
        jdbc.update("update device_credential_rotation set state = 'CANCELLED', completed_at = now() where id = ?",
                r.id());
        assertThat(cache.get(device.deviceKey()).orElseThrow().hasPending()).isTrue();
        double wrongBefore = count("deny", "wrong_secret");

        assertThat(connect(device, r.secret())).isFalse();

        assertThat(count("deny", "wrong_secret") - wrongBefore).isEqualTo(1);
        assertThat(redis.hasKey(DeviceIdentityCache.key(device.deviceKey()))).isFalse();
        assertThat(rotationRow(r.id())).containsEntry("state", "CANCELLED");
        assertThat(deviceRow(device).get("secret_hash")).isNotEqualTo(secretHasher.hash(r.secret(), r.salt()));
        // 旧密钥照常可用
        assertThat(connect(device, device.secret())).isTrue();
    }

    @Test
    void expiredPendingSecretNotPromotedBeforeSweep() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        Rotation r = startRotation(device, "ACKED");
        // 轮换已过期但清扫尚未处理：待生效密钥仍在设备行上
        jdbc.update("update device_credential_rotation set expires_at = now() - interval '1 second' where id = ?",
                r.id());
        double wrongBefore = count("deny", "wrong_secret");

        assertThat(connect(device, r.secret())).isFalse();

        assertThat(count("deny", "wrong_secret") - wrongBefore).isEqualTo(1);
        assertThat(rotationRow(r.id())).containsEntry("state", "ACKED");
        assertThat(deviceRow(device).get("pending_rotation_id")).isEqualTo(r.id());
        assertThat(deviceRow(device).get("secret_hash")).isNotEqualTo(secretHasher.hash(r.secret(), r.salt()));
        // 当前密钥照常可用
        assertThat(connect(device, device.secret())).isTrue();
    }

    @Test
    void neverAllowsOnCacheAlone() {
        // 情形一：库里根本没有待生效密钥，缓存却声称有
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        DeviceIdentity real = lookup.findForMqtt(device.deviceKey()).orElseThrow();
        String forgedSalt = secretHasher.newSalt();
        cache.put(new DeviceIdentity(real.deviceId(), real.deviceKey(), real.tenantId(), real.status(),
                real.secretVerifier(), real.secretSalt(), real.productKey(), real.tenantStatus(),
                secretHasher.verifier(secretHasher.hash("forged", forgedSalt)), forgedSalt, "r-forged"));

        assertThat(connect(device, "forged")).isFalse();
        assertThat(redis.hasKey(DeviceIdentityCache.key(device.deviceKey()))).isFalse();

        // 情形二：轮换 id 一致，但缓存里的待生效校验值与库中待生效哈希不符
        TestDevice other = createDevice(defaultTenantId(), "ENABLED");
        Rotation r = startRotation(other, "ACKED");
        DeviceIdentity withPending = lookup.findForMqtt(other.deviceKey()).orElseThrow();
        cache.put(new DeviceIdentity(withPending.deviceId(), withPending.deviceKey(), withPending.tenantId(),
                withPending.status(), withPending.secretVerifier(), withPending.secretSalt(),
                withPending.productKey(), withPending.tenantStatus(),
                secretHasher.verifier(secretHasher.hash("forged", forgedSalt)), forgedSalt, r.id()));

        assertThat(connect(other, "forged")).isFalse();
        assertThat(rotationRow(r.id())).containsEntry("state", "ACKED");
        assertThat(deviceRow(other).get("pending_rotation_id")).isEqualTo(r.id());
        assertThat(connect(other, r.secret())).isTrue();
    }

    @Test
    void databaseDownDenies(CapturedOutput output) {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        Rotation r = startRotation(device, "ACKED");
        DeviceIdentity identity = lookup.findForMqtt(device.deviceKey()).orElseThrow();
        CredentialPromotionMapper down = mock(CredentialPromotionMapper.class);
        when(down.lockDevice(anyLong(), anyString()))
                .thenThrow(new CannotGetJdbcConnectionException("connection refused"));
        CredentialPromotion failing = new CredentialPromotion(down, secretHasher, cache, tx, Clock.systemUTC());
        MqttAuthService degraded = new MqttAuthService(
                new MqttAuthProperties("tok", "transport", "tp"), lookup, secretHasher, failing,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        assertThat(failing.promote(identity, r.secret())).isEqualTo(CredentialPromotion.Result.UNAVAILABLE);
        assertThat(degraded.authenticate(device.deviceKey(), device.deviceKey(), r.secret()).allow()).isFalse();

        assertThat(rotationRow(r.id())).containsEntry("state", "ACKED");
        assertThat(output).contains("WARN").contains(r.id()).doesNotContain(r.secret());
    }
}
