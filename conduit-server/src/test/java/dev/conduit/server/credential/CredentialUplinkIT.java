package dev.conduit.server.credential;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.mqttauth.MqttAuthService;
import dev.conduit.server.pipeline.PipelineProcessor;
import dev.conduit.server.pipeline.PipelineProperties;
import dev.conduit.server.pipeline.PipelineRunner;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 凭据轮换确认的上行全链路（V0.4-B spec 4.3）：经真实上行总线与流水线处理 {@code up/credential}（CREDENTIAL_ACK），
 * 改写 PostgreSQL 中的轮换与设备待生效列。覆盖：确认 0 → ACKED；非 0 → REJECTED 并清待生效密钥（新密钥随即被拒）；
 * 已完成后迟到的确认不改字段、不进死信；用别的设备的轮换 id 进死信 UNKNOWN_ROTATION；不合法进 INVALID_CREDENTIAL_ACK；
 * 数据库不可用时确认保持未 ACK、不进死信，恢复后经认领重投处理。
 */
class CredentialUplinkIT extends IntegrationTestBase {

    @Autowired
    MessageBus bus;

    @Autowired
    PipelineRunner runner;

    @Autowired
    PipelineProcessor processor;

    @Autowired
    PipelineProperties pipelineProps;

    @Autowired
    MqttAuthService mqttAuth;

    @Autowired
    CredentialRotationSweeper sweeper;

    TestDevice device;

    @BeforeEach
    void setUp() {
        sweeper.stop();
        device = createDevice(defaultTenantId(), "ENABLED");
        drain();
    }

    /** 恢复 setUp 里停掉的清扫线程，避免影响同一 Spring 上下文里的后续测试。 */
    @AfterEach
    void restartSweeper() {
        sweeper.start();
    }

    private void drain() {
        while (runner.claimOnce() > 0) {
            // keep draining
        }
        while (runner.pollOnce() > 0) {
            // keep draining
        }
    }

    private long deviceId(TestDevice d) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
    }

    /** 直接写库预置一次 PENDING 轮换与待生效密钥，返回 {轮换 id, 新密钥明文}。 */
    private String[] startRotation(TestDevice d) {
        String id = "r-" + unique("T").toUpperCase();
        String secret = "new-" + unique("s");
        String salt = secretHasher.newSalt();
        jdbc.update("insert into device_credential_rotation (id, tenant_id, device_id, state, created_by_name, expires_at) "
                + "values (?, ?, ?, 'PENDING', '测试员', now() + interval '1 day')", id, d.tenantId(), deviceId(d));
        jdbc.update("update device set pending_secret_hash = ?, pending_secret_salt = ?, pending_rotation_id = ? "
                + "where id = ?", secretHasher.hash(secret, salt), salt, id, deviceId(d));
        return new String[]{id, secret};
    }

    private String publishAck(TestDevice d, String json) {
        return bus.publish(new RawMessage(d.productKey(), d.deviceKey(), MessageType.CREDENTIAL_ACK,
                json.getBytes(StandardCharsets.UTF_8), System.currentTimeMillis(), Map.of()));
    }

    private void process() {
        while (runner.pollOnce() > 0) {
            // 处理完本测试发布的全部消息
        }
    }

    private Map<String, Object> rotation(String id) {
        return jdbc.queryForMap("select state, acked_at, completed_at, device_code, device_message, reason "
                + "from device_credential_rotation where id = ?", id);
    }

    private Object pendingRotationId(TestDevice d) {
        return jdbc.queryForObject("select pending_rotation_id from device where device_key = ?", String.class,
                d.deviceKey());
    }

    private Optional<String> deadReason(String originalId) {
        return redis.opsForStream().range("test:dead", Range.unbounded()).stream()
                .filter(r -> originalId.equals(r.getValue().get("originalId")))
                .map(MapRecord::getValue)
                .map(v -> (String) v.get("reason"))
                .findFirst();
    }

    private long pendingCount() {
        return redis.opsForStream().pending("test:up", pipelineProps.group()).getTotalPendingMessages();
    }

    private boolean connect(TestDevice d, String password) {
        return mqttAuth.authenticate(d.deviceKey(), d.deviceKey(), password).allow();
    }

    @Test
    void ackZeroMovesToAcked() {
        String[] r = startRotation(device);

        String msg = publishAck(device, "{\"id\":\"" + r[0] + "\",\"code\":0,\"message\":\"已保存\"}");
        process();

        Map<String, Object> row = rotation(r[0]);
        assertThat(row.get("state")).isEqualTo("ACKED");
        assertThat(row.get("acked_at")).isNotNull();
        assertThat(row.get("completed_at")).isNull();
        assertThat(row.get("device_code")).isEqualTo(0);
        assertThat(row.get("device_message")).isEqualTo("已保存");
        assertThat(pendingRotationId(device)).isEqualTo(r[0]);
        assertThat(deadReason(msg)).isEmpty();
        assertThat(pendingCount()).isZero();
        // ACKED 后用新密钥连上即完成
        assertThat(connect(device, r[1])).isTrue();
        assertThat(rotation(r[0]).get("state")).isEqualTo("COMPLETED");
    }

    @Test
    void ackNonZeroRejectsAndClearsPending() {
        String[] r = startRotation(device);
        // 缓存里留着带待生效密钥的身份，验证拒绝后被清掉
        assertThat(connect(device, device.secret())).isTrue();

        publishAck(device, "{\"id\":\"" + r[0] + "\",\"code\":1,\"message\":\"解密失败\"}");
        process();

        Map<String, Object> row = rotation(r[0]);
        assertThat(row.get("state")).isEqualTo("REJECTED");
        assertThat(row.get("completed_at")).isNotNull();
        assertThat(row.get("device_code")).isEqualTo(1);
        assertThat(row.get("device_message")).isEqualTo("解密失败");
        assertThat(pendingRotationId(device)).isNull();
        assertThat(connect(device, r[1])).isFalse();
        assertThat(connect(device, device.secret())).isTrue();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void lateAckAfterCompletionIsIgnored() {
        String[] r = startRotation(device);
        // 确认送达前设备已用新密钥连上：PENDING 直接 COMPLETED
        assertThat(connect(device, r[1])).isTrue();
        assertThat(rotation(r[0]).get("state")).isEqualTo("COMPLETED");

        String late = publishAck(device, "{\"id\":\"" + r[0] + "\",\"code\":0}");
        String lateReject = publishAck(device, "{\"id\":\"" + r[0] + "\",\"code\":2}");
        process();

        Map<String, Object> row = rotation(r[0]);
        assertThat(row.get("state")).isEqualTo("COMPLETED");
        assertThat(row.get("acked_at")).isNull();
        assertThat(row.get("device_code")).isNull();
        assertThat(deadReason(late)).isEmpty();
        assertThat(deadReason(lateReject)).isEmpty();
        assertThat(pendingCount()).isZero();
        assertThat(connect(device, r[1])).isTrue();
    }

    @Test
    void forgedIdFromOtherDeviceIsUnknownRotation() {
        String[] r = startRotation(device);
        TestDevice other = createDevice(defaultTenantId(), "ENABLED");

        String forged = publishAck(other, "{\"id\":\"" + r[0] + "\",\"code\":1}");
        String missing = publishAck(device, "{\"id\":\"r-NOSUCH\",\"code\":0}");
        process();

        assertThat(deadReason(forged)).contains("UNKNOWN_ROTATION");
        assertThat(deadReason(missing)).contains("UNKNOWN_ROTATION");
        assertThat(rotation(r[0]).get("state")).isEqualTo("PENDING");
        assertThat(pendingRotationId(device)).isEqualTo(r[0]);
        assertThat(pendingCount()).isZero();
    }

    @Test
    void invalidAckIsDeadLettered() {
        String[] r = startRotation(device);

        String noId = publishAck(device, "{\"code\":0}");
        String badCode = publishAck(device, "{\"id\":\"" + r[0] + "\",\"code\":\"0\"}");
        String longMessage = publishAck(device, "{\"id\":\"" + r[0] + "\",\"code\":1,\"message\":\""
                + "x".repeat(257) + "\"}");
        process();

        assertThat(deadReason(noId)).contains("INVALID_CREDENTIAL_ACK");
        assertThat(deadReason(badCode)).contains("INVALID_CREDENTIAL_ACK");
        assertThat(deadReason(longMessage)).contains("INVALID_CREDENTIAL_ACK");
        assertThat(rotation(r[0]).get("state")).isEqualTo("PENDING");
        assertThat(pendingCount()).isZero();
    }

    @Test
    void postgresDownLeavesAckUnacked() {
        String[] r = startRotation(device);
        Object real = ReflectionTestUtils.getField(processor, "credentials");
        CredentialAckHandler down = mock(CredentialAckHandler.class);
        when(down.apply(anyLong(), anyString(), any()))
                .thenThrow(new CannotGetJdbcConnectionException("connection refused"));
        String msg;
        ReflectionTestUtils.setField(processor, "credentials", down);
        try {
            msg = publishAck(device, "{\"id\":\"" + r[0] + "\",\"code\":0}");
            process();

            // 可恢复错误：不 ACK、不进死信、不原地重试
            assertThat(pendingCount()).isEqualTo(1);
            assertThat(deadReason(msg)).isEmpty();
            assertThat(rotation(r[0]).get("state")).isEqualTo("PENDING");
        } finally {
            ReflectionTestUtils.setField(processor, "credentials", real);
        }

        // 数据库恢复后由认领重投处理
        drain();
        assertThat(rotation(r[0]).get("state")).isEqualTo("ACKED");
        assertThat(deadReason(msg)).isEmpty();
        assertThat(pendingCount()).isZero();
    }
}
