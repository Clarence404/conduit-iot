package dev.conduit.server.device;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.mqttauth.MqttAuthService;
import dev.conduit.server.pipeline.PipelineRunner;
import dev.conduit.server.support.IntegrationTestBase;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 设备退役（V0.4-B）：不可逆、取消进行中的轮换、鉴权拒绝、指令与影子 409、删除写保留表、导入拒绝保留 Key、
 * 读不受影响、列表筛选、已退役设备的上报进死信；以及重置密钥与停用对进行中轮换的取消。
 * V0.4-C：退役、停用取消进行中的固件升级（下载令牌随之失效），重置密钥不影响升级。
 */
class DeviceRetireIT extends IntegrationTestBase {

    @Autowired
    MqttAuthService mqttAuth;

    @Autowired
    MeterRegistry meters;

    @Autowired
    MessageBus bus;

    @Autowired
    PipelineRunner runner;

    @Autowired
    DeviceIdentityCache identityCache;

    String auth;

    @BeforeEach
    void setUp() throws Exception {
        auth = bearer(loginAsAdmin());
        while (runner.claimOnce() > 0) {
            // 清掉其他测试遗留的待处理消息
        }
        while (runner.pollOnce() > 0) {
            // keep draining
        }
    }

    private long deviceId(TestDevice d) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
    }

    /** 为设备预置一次进行中的轮换与待生效密钥，返回 {轮换 id, 新密钥明文}。 */
    private String[] startRotation(TestDevice d, String state) {
        String id = unique("r-");
        String secret = "new-" + unique("s");
        String salt = secretHasher.newSalt();
        jdbc.update("insert into device_credential_rotation (id, tenant_id, device_id, state, created_by_name, expires_at) "
                + "values (?, ?, ?, ?, '测试员', now() + interval '1 day')", id, d.tenantId(), deviceId(d), state);
        jdbc.update("update device set pending_secret_hash = ?, pending_secret_salt = ?, pending_rotation_id = ? where id = ?",
                secretHasher.hash(secret, salt), salt, id, deviceId(d));
        identityCache.evict(d.deviceKey());
        return new String[]{id, secret, salt};
    }

    private Map<String, Object> rotationRow(String id) {
        return jdbc.queryForMap("select state, reason, completed_at from device_credential_rotation where id = ?", id);
    }

    private void retire(TestDevice d) throws Exception {
        mvc.perform(post("/api/v1/devices/{dk}/retire", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());
    }

    private double denied(String reason) {
        var counter = meters.find("conduit.mqtt.auth").tag("result", "deny").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void retireCancelsRotationAndDeniesAuth() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        String[] rotation = startRotation(d, "PENDING");
        double before = denied("device_retired");

        mvc.perform(post("/api/v1/devices/{dk}/retire", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RETIRED"));

        Map<String, Object> row = jdbc.queryForMap("select status, secret_hash, secret_salt, pending_rotation_id, "
                + "pending_secret_hash, retired_at, retired_by_name from device where id = ?", deviceId(d));
        assertThat(row.get("status")).isEqualTo("RETIRED");
        assertThat(row.get("secret_hash")).isEqualTo("0".repeat(64));
        assertThat(row.get("secret_salt")).isEqualTo("0".repeat(32));
        assertThat(row.get("pending_rotation_id")).isNull();
        assertThat(row.get("pending_secret_hash")).isNull();
        assertThat(row.get("retired_at")).isNotNull();
        assertThat(row.get("retired_by_name")).isEqualTo("admin");
        assertThat(rotationRow(rotation[0])).containsEntry("state", "CANCELLED").containsEntry("reason", "RETIRED");
        assertThat(rotationRow(rotation[0]).get("completed_at")).isNotNull();

        assertThat(mqttAuth.authenticate(d.deviceKey(), d.deviceKey(), d.secret()).allow()).isFalse();
        assertThat(mqttAuth.authenticate(d.deviceKey(), d.deviceKey(), rotation[1]).allow()).isFalse();
        assertThat(denied("device_retired")).isGreaterThan(before);
    }

    @Test
    void retireTwiceIs409() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "DISABLED");
        retire(d);

        mvc.perform(post("/api/v1/devices/{dk}/retire", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_RETIRED"));
    }

    @Test
    void retireUnknownDeviceIs404() throws Exception {
        mvc.perform(post("/api/v1/devices/{dk}/retire", unique("ghost")).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound());
    }

    @Test
    void putOnRetiredIs409() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        retire(d);

        for (String target : List.of("ENABLED", "DISABLED")) {
            mvc.perform(put("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"改名\",\"status\":\"" + target + "\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("DEVICE_RETIRED"));
        }
        assertThat(jdbc.queryForObject("select status from device where id = ?", String.class, deviceId(d)))
                .isEqualTo("RETIRED");
    }

    @Test
    void resetSecretOnRetiredIs409() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        retire(d);

        mvc.perform(post("/api/v1/devices/{dk}/reset-secret", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_RETIRED"));
        assertThat(jdbc.queryForObject("select secret_hash from device where id = ?", String.class, deviceId(d)))
                .isEqualTo("0".repeat(64));
    }

    @Test
    void commandAndShadowOnRetiredAre409() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        retire(d);

        mvc.perform(post("/api/v1/devices/{dk}/commands", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"service\":\"setValve\",\"params\":{}}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_RETIRED"));
        mvc.perform(patch("/api/v1/devices/{dk}/shadow/desired", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"desired\":{\"valve\":true},\"expectedVersion\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_RETIRED"));
        mvc.perform(post("/api/v1/devices/{dk}/shadow/resync", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_RETIRED"));
    }

    @Test
    void deleteRetiredWritesTombstone() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        String[] rotation = startRotation(d, "PENDING");
        retire(d);
        // retire 已取消轮换；再造一条终态轮换，验证删除设备时轮换记录随外键级联消失
        assertThat(rotationRow(rotation[0])).containsEntry("state", "CANCELLED");

        mvc.perform(delete("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());

        Map<String, Object> tomb = jdbc.queryForMap(
                "select tenant_id, retired_at, deleted_at from device_key_tombstone where device_key = ?", d.deviceKey());
        assertThat(((Number) tomb.get("tenant_id")).longValue()).isEqualTo(defaultTenantId());
        assertThat(tomb.get("retired_at")).isNotNull();
        assertThat(tomb.get("deleted_at")).isNotNull();
        assertThat(jdbc.queryForObject("select count(*) from device_credential_rotation where id = ?", Integer.class,
                rotation[0])).isZero();
    }

    @Test
    void deleteOfNonRetiredDeviceWritesNoTombstone() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");

        mvc.perform(delete("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("select count(*) from device_key_tombstone where device_key = ?", Integer.class,
                d.deviceKey())).isZero();
    }

    @Test
    void tombstonedKeyRejectedByImport() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        retire(d);
        mvc.perform(delete("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());
        String csv = "name,deviceKey\n复用旧 Key," + d.deviceKey() + "\n";

        mvc.perform(multipart("/api/v1/device-imports")
                        .file(new MockMultipartFile("file", "d.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8)))
                        .param("productKey", d.productKey()).param("dryRun", "true")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(0))
                .andExpect(jsonPath("$.errors[0].row").value(2))
                .andExpect(jsonPath("$.errors[0].column").value("deviceKey"))
                .andExpect(jsonPath("$.errors[0].message").value(org.hamcrest.Matchers.containsString("保留")));
    }

    @Test
    void retiredStillReadable() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        retire(d);

        mvc.perform(get("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RETIRED"));
        mvc.perform(get("/api/v1/devices/{dk}/commands", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/devices/{dk}/latest", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());
    }

    @Test
    void listFilterRetired() throws Exception {
        TestDevice retired = createDevice(defaultTenantId(), "ENABLED");
        retire(retired);
        TestDevice other = createDevice(defaultTenantId(), "ENABLED");

        mvc.perform(get("/api/v1/devices").param("status", "RETIRED").param("size", "100")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.deviceKey=='" + retired.deviceKey() + "')]").exists())
                .andExpect(jsonPath("$.items[?(@.deviceKey=='" + other.deviceKey() + "')]").doesNotExist());
        mvc.perform(get("/api/v1/devices").param("status", "retired").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/devices").param("status", "GONE").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isBadRequest());
    }

    @Test
    void retiredDeviceUplinkDeadLettersDeviceDisabled() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        retire(d);
        String id = bus.publish(new RawMessage(d.productKey(), d.deviceKey(), MessageType.PROPERTY,
                "{\"params\":{\"Ua\":1}}".getBytes(StandardCharsets.UTF_8), System.currentTimeMillis(), Map.of()));

        runner.pollOnce();

        List<MapRecord<String, Object, Object>> dead = redis.opsForStream().range("test:dead", Range.unbounded());
        Optional<String> reason = dead.stream().filter(r -> id.equals(r.getValue().get("originalId")))
                .map(r -> (String) r.getValue().get("reason")).findFirst();
        assertThat(reason).contains("DEVICE_DISABLED");
    }

    @Test
    void resetDuringRotationRejectsPendingSecret() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        String[] rotation = startRotation(d, "ACKED");
        var before = jdbc.queryForObject("select secret_updated_at from device where id = ?",
                java.sql.Timestamp.class, deviceId(d));

        String body = mvc.perform(post("/api/v1/devices/{dk}/reset-secret", d.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String fresh = JsonPath.read(body, "$.deviceSecret");

        assertThat(rotationRow(rotation[0])).containsEntry("state", "CANCELLED").containsEntry("reason", "RESET");
        assertThat(jdbc.queryForObject("select pending_rotation_id from device where id = ?", String.class, deviceId(d)))
                .isNull();
        assertThat(mqttAuth.authenticate(d.deviceKey(), d.deviceKey(), rotation[1]).allow()).isFalse();
        assertThat(mqttAuth.authenticate(d.deviceKey(), d.deviceKey(), d.secret()).allow()).isFalse();
        assertThat(mqttAuth.authenticate(d.deviceKey(), d.deviceKey(), fresh).allow()).isTrue();
        var after = jdbc.queryForObject("select secret_updated_at from device where id = ?",
                java.sql.Timestamp.class, deviceId(d));
        assertThat(after).isAfter(before);
    }

    @Test
    void disableCancelsActiveRotation() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        String[] rotation = startRotation(d, "PENDING");

        mvc.perform(put("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"停用中\",\"status\":\"DISABLED\"}"))
                .andExpect(status().isOk());

        assertThat(rotationRow(rotation[0])).containsEntry("state", "CANCELLED").containsEntry("reason", "DISABLED");
        assertThat(jdbc.queryForObject("select pending_rotation_id from device where id = ?", String.class, deviceId(d)))
                .isNull();
        assertThat(mqttAuth.authenticate(d.deviceKey(), d.deviceKey(), rotation[1]).allow()).isFalse();
    }

    /** 为设备上传一个固件包并直接写入一次进行中的升级（令牌已知），返回 {升级 id, 令牌}。 */
    private String[] startUpgrade(TestDevice d) throws Exception {
        String body = mvc.perform(multipart("/api/v1/products/{pk}/firmware", d.productKey())
                        .file(new MockMultipartFile("file", "fw.bin", "application/octet-stream", new byte[]{1, 2, 3}))
                        .param("version", "5.0.0").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long packageId = ((Number) JsonPath.read(body, "$.id")).longValue();
        String id = unique("u-");
        String token = unique("tok");
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8)));
        jdbc.update("""
                insert into device_ota_upgrade (id, tenant_id, device_id, package_id, target_version, state, token_hash,
                                                created_by_name, notified_at, expires_at)
                values (?, ?, ?, ?, '5.0.0', 'NOTIFIED', ?, '测试员', now(), now() + interval '1 hour')
                """, id, d.tenantId(), deviceId(d), packageId, hash);
        return new String[]{id, token};
    }

    private Map<String, Object> upgradeRow(String id) {
        return jdbc.queryForMap("select state, reason, finished_at from device_ota_upgrade where id = ?", id);
    }

    private int download(String[] upgrade) throws Exception {
        return mvc.perform(get("/api/v1/ota/download/{id}", upgrade[0])
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + upgrade[1])).andReturn().getResponse().getStatus();
    }

    @Test
    void retireCancelsUpgradeAndDownload404() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        String[] upgrade = startUpgrade(d);
        assertThat(download(upgrade)).isEqualTo(200);

        retire(d);

        assertThat(upgradeRow(upgrade[0])).containsEntry("state", "CANCELLED").containsEntry("reason", "RETIRED");
        assertThat(upgradeRow(upgrade[0]).get("finished_at")).isNotNull();
        assertThat(download(upgrade)).isEqualTo(404);
    }

    @Test
    void disableCancelsUpgrade() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        String[] upgrade = startUpgrade(d);

        mvc.perform(put("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"停用中\",\"status\":\"DISABLED\"}"))
                .andExpect(status().isOk());

        assertThat(upgradeRow(upgrade[0])).containsEntry("state", "CANCELLED").containsEntry("reason", "DISABLED");
        // 重新启用后旧令牌仍无效（升级已结束）
        mvc.perform(put("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"启用\",\"status\":\"ENABLED\"}"))
                .andExpect(status().isOk());
        assertThat(download(upgrade)).isEqualTo(404);
    }

    @Test
    void resetSecretKeepsUpgrade() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        String[] upgrade = startUpgrade(d);

        mvc.perform(post("/api/v1/devices/{dk}/reset-secret", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());

        assertThat(upgradeRow(upgrade[0])).containsEntry("state", "NOTIFIED");
        assertThat(download(upgrade)).isEqualTo(200);
    }
}
