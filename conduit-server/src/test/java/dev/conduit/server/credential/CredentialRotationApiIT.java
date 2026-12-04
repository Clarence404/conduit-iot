package dev.conduit.server.credential;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.command.DownlinkCodec;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.mqttauth.MqttAuthService;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.ResultActions;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 在线轮换接口（V0.4-B spec 4.5，shadow 授权模式）：下行条目只有密文（用旧密钥按协议独立解出的新密钥能通过鉴权并提升）、
 * 取代进行中的轮换、取消后待生效密钥被拒、终态取消 409、记录倒序、设备视图显示进行中的轮换、只读 403、租户管理员可发起。
 * 测试期间停掉过期清扫线程，避免它在断言之间改状态。
 */
class CredentialRotationApiIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    PresenceStore presence;

    @Autowired
    DownlinkBusProperties downProps;

    @Autowired
    MqttAuthService mqttAuth;

    @Autowired
    CredentialRotationSweeper sweeper;

    String admin;
    TestDevice device;

    @BeforeEach
    void setUp() throws Exception {
        sweeper.stop();
        admin = bearer(loginAsAdmin());
        device = createDevice(defaultTenantId(), "ENABLED");
        presence.apply(device.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
    }

    @AfterEach
    void restartSweeper() {
        sweeper.start();
    }

    private ResultActions issue(String token, TestDevice d) throws Exception {
        return mvc.perform(post("/api/v1/devices/{dk}/credential-rotations", d.deviceKey())
                .header(HttpHeaders.AUTHORIZATION, token));
    }

    private String issueId(TestDevice d) throws Exception {
        String body = issue(admin, d).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private List<DownlinkCommand> downlinkFor(String deviceKey) {
        if (!Boolean.TRUE.equals(redis.hasKey(downProps.streamKey()))) {
            return List.of();
        }
        return redis.opsForStream().range(downProps.streamKey(), Range.unbounded()).stream()
                .map(r -> {
                    Map<String, String> fields = new LinkedHashMap<>();
                    r.getValue().forEach((k, v) -> fields.put(String.valueOf(k), String.valueOf(v)));
                    return DownlinkCodec.fromFields(fields);
                })
                .filter(c -> c.deviceKey().equals(deviceKey)).toList();
    }

    private Map<String, Object> deviceRow(TestDevice d) {
        return jdbc.queryForMap("select secret_hash, secret_salt, pending_secret_hash, pending_rotation_id, "
                + "secret_updated_at from device where device_key = ?", d.deviceKey());
    }

    private String state(String rotationId) {
        return jdbc.queryForObject("select state from device_credential_rotation where id = ?", String.class,
                rotationId);
    }

    private boolean connect(TestDevice d, String password) {
        return mqttAuth.authenticate(d.deviceKey(), d.deviceKey(), password).allow();
    }

    /** 设备侧：按 spec 4.3 只用旧明文密钥与报文解出新密钥（不借助平台代码）。 */
    private static String decrypt(String oldSecret, String deviceKey, JsonNode body) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        String h = HexFormat.of().formatHex(sha.digest((body.get("salt").asText() + oldSecret)
                .getBytes(StandardCharsets.UTF_8)));
        byte[] key = MessageDigest.getInstance("SHA-256")
                .digest(("conduit-credential-v1:" + h).getBytes(StandardCharsets.UTF_8));
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, Base64.getDecoder().decode(body.get("nonce").asText())));
        c.updateAAD((deviceKey + "|" + body.get("id").asText()).getBytes(StandardCharsets.UTF_8));
        return new String(c.doFinal(Base64.getDecoder().decode(body.get("ciphertext").asText())),
                StandardCharsets.UTF_8);
    }

    @Test
    void downlinkEntryCarriesOnlyCiphertext() throws Exception {
        String id = issueId(device);

        List<DownlinkCommand> down = downlinkFor(device.deviceKey());
        assertThat(down).hasSize(1);
        DownlinkCommand c = down.getFirst();
        assertThat(c.kind()).isEqualTo(DownlinkCommand.Kind.CREDENTIAL);
        assertThat(c.topic()).isEqualTo("down/credential");
        assertThat(c.commandId()).isEqualTo(id);
        assertThat(state(id)).isEqualTo("PENDING");

        Map<String, Object> row = deviceRow(device);
        String currentHash = (String) row.get("secret_hash");
        String pendingHash = (String) row.get("pending_secret_hash");
        assertThat(row.get("pending_rotation_id")).isEqualTo(id);
        // 整个流条目（各字段）都不含明文、当前 / 待生效哈希与它们的校验值
        String raw = redis.opsForStream().range(downProps.streamKey(), Range.unbounded()).stream()
                .filter(r -> String.valueOf(r.getValue()).contains(device.deviceKey()))
                .map(r -> String.valueOf(r.getValue())).reduce("", String::concat);
        assertThat(raw).doesNotContain(device.secret()).doesNotContain(currentHash).doesNotContain(pendingHash)
                .doesNotContain(secretHasher.verifier(currentHash)).doesNotContain(secretHasher.verifier(pendingHash));

        JsonNode body = JSON.readTree(c.payload());
        String newSecret = decrypt(device.secret(), device.deviceKey(), body);
        assertThat(raw).doesNotContain(newSecret);
        assertThat(secretHasher.hash(newSecret, (String) jdbc.queryForObject(
                "select pending_secret_salt from device where device_key = ?", String.class, device.deviceKey())))
                .isEqualTo(pendingHash);

        // 新密钥连上即提升：轮换完成、旧密钥失效
        assertThat(connect(device, newSecret)).isTrue();
        assertThat(state(id)).isEqualTo("COMPLETED");
        assertThat(deviceRow(device).get("pending_rotation_id")).isNull();
        assertThat(connect(device, device.secret())).isFalse();
        assertThat(connect(device, newSecret)).isTrue();
    }

    @Test
    void supersedesActiveRotation() throws Exception {
        String first = issueId(device);
        String second = issueId(device);

        assertThat(state(first)).isEqualTo("SUPERSEDED");
        assertThat(state(second)).isEqualTo("PENDING");
        assertThat(deviceRow(device).get("pending_rotation_id")).isEqualTo(second);
        assertThat(jdbc.queryForObject("select count(*) from device_credential_rotation where device_id = "
                + "(select id from device where device_key = ?) and state in ('PENDING', 'ACKED')", Integer.class,
                device.deviceKey())).isEqualTo(1);

        // 第一次轮换的密钥已作废，第二次的可用；两条报文都用当前（旧）密钥加密
        List<DownlinkCommand> down = downlinkFor(device.deviceKey());
        assertThat(down).hasSize(2);
        String firstSecret = decrypt(device.secret(), device.deviceKey(), JSON.readTree(down.get(0).payload()));
        String secondSecret = decrypt(device.secret(), device.deviceKey(), JSON.readTree(down.get(1).payload()));
        assertThat(connect(device, firstSecret)).isFalse();
        assertThat(connect(device, secondSecret)).isTrue();
        assertThat(state(second)).isEqualTo("COMPLETED");
    }

    @Test
    void cancelThenPendingSecretRejected() throws Exception {
        String id = issueId(device);
        String newSecret = decrypt(device.secret(), device.deviceKey(),
                JSON.readTree(downlinkFor(device.deviceKey()).getFirst().payload()));
        // 先让缓存里留着带待生效密钥的身份，验证取消后缓存被清、不会凭缓存放行
        assertThat(connect(device, device.secret())).isTrue();

        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations/{id}/cancel", device.deviceKey(), id)
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CANCELLED"))
                .andExpect(jsonPath("$.completedAt").isNotEmpty());

        assertThat(state(id)).isEqualTo("CANCELLED");
        assertThat(deviceRow(device).get("pending_rotation_id")).isNull();
        assertThat(connect(device, newSecret)).isFalse();
        assertThat(connect(device, device.secret())).isTrue();
    }

    @Test
    void cancelTerminalIs409() throws Exception {
        String id = issueId(device);
        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations/{id}/cancel", device.deviceKey(), id)
                .header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());

        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations/{id}/cancel", device.deviceKey(), id)
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ROTATION_STATE_CONFLICT"));
        // 不属于该设备的轮换 404
        TestDevice other = createDevice(defaultTenantId(), "ENABLED");
        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations/{id}/cancel", other.deviceKey(), id)
                .header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isNotFound());
    }

    @Test
    void issueRejectsOfflineDisabledAndRetired() throws Exception {
        TestDevice offline = createDevice(defaultTenantId(), "ENABLED");
        issue(admin, offline).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEVICE_OFFLINE"));
        TestDevice disabled = createDevice(defaultTenantId(), "DISABLED");
        presence.apply(disabled.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        issue(admin, disabled).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEVICE_DISABLED"));
        TestDevice retired = createDevice(defaultTenantId(), "RETIRED");
        issue(admin, retired).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEVICE_RETIRED"));
        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations", "no-such-device")
                .header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isNotFound());
        assertThat(downlinkFor(offline.deviceKey())).isEmpty();
    }

    @Test
    void listNewestFirst() throws Exception {
        String first = issueId(device);
        String second = issueId(device);
        String third = issueId(device);

        mvc.perform(get("/api/v1/devices/{dk}/credential-rotations", device.deviceKey())
                        .param("page", "1").param("size", "2")
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(third))
                .andExpect(jsonPath("$.items[0].state").value("PENDING"))
                .andExpect(jsonPath("$.items[0].createdByName").value("admin"))
                .andExpect(jsonPath("$.items[1].id").value(second))
                .andExpect(jsonPath("$.items[1].state").value("SUPERSEDED"));
        assertThat(state(first)).isEqualTo("SUPERSEDED");
    }

    @Test
    void deviceViewShowsActiveRotation() throws Exception {
        mvc.perform(get("/api/v1/devices/{dk}", device.deviceKey()).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activeRotation").doesNotExist())
                .andExpect(jsonPath("$.secretUpdatedAt").isNotEmpty());

        String id = issueId(device);

        mvc.perform(get("/api/v1/devices/{dk}", device.deviceKey()).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activeRotation.id").value(id))
                .andExpect(jsonPath("$.activeRotation.state").value("PENDING"))
                .andExpect(jsonPath("$.activeRotation.expiresAt").isNotEmpty());
        // 列表同样带出（批量一次查询）
        mvc.perform(get("/api/v1/devices").param("keyword", device.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].activeRotation.id").value(id));
    }

    @Test
    void viewerCannotIssueOrCancelButCanList() throws Exception {
        String id = issueId(device);
        String viewer = bearer(login(createUser(defaultTenantId(), Roles.TENANT_VIEWER, false), TEST_PASSWORD));

        issue(viewer, device).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations/{id}/cancel", device.deviceKey(), id)
                .header(HttpHeaders.AUTHORIZATION, viewer)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/devices/{dk}/credential-rotations", device.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(id));
        assertThat(state(id)).isEqualTo("PENDING");
    }

    @Test
    void shadowModeTenantAdminCanIssue() throws Exception {
        String otherAdmin = bearer(login(createUser(defaultTenantId(), Roles.TENANT_ADMIN, false), TEST_PASSWORD));

        issue(otherAdmin, device).andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("PENDING"))
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.expiresAt").isNotEmpty());
    }
}
