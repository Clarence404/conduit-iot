package dev.conduit.server.ota;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.command.DownlinkCodec;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 单台升级接口（V0.4-C spec 4.3，shadow 授权模式）：下行条目种类 OTA、地址拼接与令牌哈希、取代进行中的升级、
 * 终态取消 409、记录倒序、设备视图带固件版本与进行中的升级、未上报版本可发起 / 同版本 409、前置检查、只读 403、
 * 其他租户管理员可发起。
 */
class OtaUpgradeApiIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    PresenceStore presence;

    @Autowired
    DownlinkBusProperties downProps;

    String admin;
    TestDevice device;
    long packageId;

    @BeforeEach
    void setUp() throws Exception {
        admin = bearer(loginAsAdmin());
        device = createDevice(defaultTenantId(), "ENABLED");
        presence.apply(device.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        packageId = uploadPackage(device.productKey(), "1.2.0", new byte[]{1, 2, 3, 4, 5});
    }

    long uploadPackage(String productKey, String version, byte[] data) throws Exception {
        String body = mvc.perform(multipart("/api/v1/products/{pk}/firmware", productKey)
                        .file(new MockMultipartFile("file", "fw.bin", "application/octet-stream", data))
                        .param("version", version).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private ResultActions issue(String token, TestDevice d, long pkgId, Integer timeout) throws Exception {
        String content = timeout == null ? "{\"packageId\":" + pkgId + "}"
                : "{\"packageId\":" + pkgId + ",\"timeoutMinutes\":" + timeout + "}";
        return mvc.perform(post("/api/v1/devices/{dk}/ota-upgrades", d.deviceKey())
                .header(HttpHeaders.AUTHORIZATION, token).contentType(MediaType.APPLICATION_JSON).content(content));
    }

    private String issueId(TestDevice d) throws Exception {
        String body = issue(admin, d, packageId, null).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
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

    private Map<String, Object> row(String id) {
        return jdbc.queryForMap("select state, reason, finished_at, token_hash, expires_at, notified_at, created_at, "
                + "from_version, target_version, package_id from device_ota_upgrade where id = ?", id);
    }

    @Test
    void downlinkEntryIsOtaWithUrlAndToken() throws Exception {
        String body = issue(admin, device, packageId, 30).andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("NOTIFIED"))
                .andExpect(jsonPath("$.targetVersion").value("1.2.0"))
                .andExpect(jsonPath("$.packageId").value(packageId))
                .andExpect(jsonPath("$.createdByName").value("admin"))
                .andExpect(jsonPath("$.token").doesNotExist())
                .andExpect(jsonPath("$.tokenHash").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(body, "$.id");

        List<DownlinkCommand> down = downlinkFor(device.deviceKey());
        assertThat(down).hasSize(1);
        DownlinkCommand c = down.getFirst();
        assertThat(c.kind()).isEqualTo(DownlinkCommand.Kind.OTA);
        assertThat(c.topic()).isEqualTo("down/ota");
        assertThat(c.commandId()).isEqualTo(id);
        assertThat(c.productKey()).isEqualTo(device.productKey());

        JsonNode payload = JSON.readTree(c.payload());
        List<String> names = new ArrayList<>();
        payload.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactly("id", "version", "url", "token", "size", "sha256", "sign", "signAlg", "ts",
                "expiresAt");
        assertThat(payload.get("url").asText()).isEqualTo("http://localhost:8090/api/v1/ota/download/" + id);
        assertThat(payload.get("size").asLong()).isEqualTo(5);
        Map<String, Object> row = row(id);
        String token = payload.get("token").asText();
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8)));
        assertThat(row.get("token_hash")).isEqualTo(hash);
        assertThat(row.get("state")).isEqualTo("NOTIFIED");
        assertThat(row.get("notified_at")).isNotNull();
        assertThat(((java.sql.Timestamp) row.get("expires_at")).toInstant().toEpochMilli())
                .isEqualTo(payload.get("expiresAt").asLong());
        assertThat(payload.get("expiresAt").asLong() - payload.get("ts").asLong()).isEqualTo(30 * 60_000L);
        assertThat(payload.get("sha256").asText()).isEqualTo(jdbc.queryForObject(
                "select sha256 from ota_package where id = ?", String.class, packageId));
    }

    @Test
    void supersedesActiveUpgrade() throws Exception {
        String first = issueId(device);
        String second = issueId(device);

        assertThat(row(first)).containsEntry("state", "CANCELLED").containsEntry("reason", "SUPERSEDED");
        assertThat(row(first).get("finished_at")).isNotNull();
        assertThat(row(second)).containsEntry("state", "NOTIFIED");
        assertThat(jdbc.queryForObject("select count(*) from device_ota_upgrade where device_id = "
                        + "(select id from device where device_key = ?) and state in ('NOTIFIED', 'IN_PROGRESS')",
                Integer.class, device.deviceKey())).isEqualTo(1);
    }

    @Test
    void cancelTerminalIs409() throws Exception {
        String id = issueId(device);
        mvc.perform(post("/api/v1/devices/{dk}/ota-upgrades/{id}/cancel", device.deviceKey(), id)
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CANCELLED"))
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.finishedAt").isNotEmpty());

        mvc.perform(post("/api/v1/devices/{dk}/ota-upgrades/{id}/cancel", device.deviceKey(), id)
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("UPGRADE_STATE_CONFLICT"));
        // 不属于该设备的升级 404
        TestDevice other = createDevice(defaultTenantId(), "ENABLED");
        mvc.perform(post("/api/v1/devices/{dk}/ota-upgrades/{id}/cancel", other.deviceKey(), id)
                .header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isNotFound());
    }

    @Test
    void listNewestFirst() throws Exception {
        String first = issueId(device);
        String second = issueId(device);
        String third = issueId(device);

        mvc.perform(get("/api/v1/devices/{dk}/ota-upgrades", device.deviceKey())
                        .param("page", "1").param("size", "2")
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(third))
                .andExpect(jsonPath("$.items[0].state").value("NOTIFIED"))
                .andExpect(jsonPath("$.items[0].lateResult").value(false))
                .andExpect(jsonPath("$.items[1].id").value(second))
                .andExpect(jsonPath("$.items[1].state").value("CANCELLED"));
        assertThat(row(first)).containsEntry("state", "CANCELLED");
    }

    @Test
    void deviceViewShowsFirmwareAndActiveUpgrade() throws Exception {
        jdbc.update("update device set firmware_version = '1.0.0', firmware_changed_at = now() where device_key = ?",
                device.deviceKey());
        mvc.perform(get("/api/v1/devices/{dk}", device.deviceKey()).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.firmwareVersion").value("1.0.0"))
                .andExpect(jsonPath("$.firmwareChangedAt").isNotEmpty())
                .andExpect(jsonPath("$.activeUpgrade").doesNotExist());

        String id = issueId(device);

        mvc.perform(get("/api/v1/devices/{dk}", device.deviceKey()).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activeUpgrade.id").value(id))
                .andExpect(jsonPath("$.activeUpgrade.targetVersion").value("1.2.0"))
                .andExpect(jsonPath("$.activeUpgrade.state").value("NOTIFIED"))
                .andExpect(jsonPath("$.activeUpgrade.expiresAt").isNotEmpty());
        mvc.perform(get("/api/v1/devices").param("keyword", device.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].firmwareVersion").value("1.0.0"))
                .andExpect(jsonPath("$.items[0].activeUpgrade.id").value(id));
        assertThat(row(id)).containsEntry("from_version", "1.0.0");
    }

    @Test
    void unreportedVersionCanUpgrade() throws Exception {
        String id = issueId(device);
        assertThat(row(id).get("from_version")).isNull();

        jdbc.update("update device set firmware_version = '1.2.0' where device_key = ?", device.deviceKey());
        issue(admin, device, packageId, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_AT_VERSION"));
    }

    @Test
    void issueRejectsBadRequests() throws Exception {
        TestDevice offline = createDevice(defaultTenantId(), "ENABLED");
        long offlinePkg = uploadPackage(offline.productKey(), "2.0.0", new byte[]{9});
        issue(admin, offline, offlinePkg, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_OFFLINE"));
        TestDevice disabled = createDevice(defaultTenantId(), "DISABLED");
        presence.apply(disabled.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        issue(admin, disabled, packageId, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_DISABLED"));
        TestDevice retired = createDevice(defaultTenantId(), "RETIRED");
        issue(admin, retired, packageId, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_RETIRED"));
        // 包属于另一个产品
        issue(admin, device, offlinePkg, null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PACKAGE_NOT_FOUND"));
        issue(admin, device, packageId, 4).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        issue(admin, device, packageId, 1441).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/devices/{dk}/ota-upgrades", "no-such-device")
                .header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"packageId\":" + packageId + "}")).andExpect(status().isNotFound());
        assertThat(downlinkFor(offline.deviceKey())).isEmpty();
        assertThat(downlinkFor(device.deviceKey())).isEmpty();
    }

    @Test
    void viewerCannotIssueOrCancelButCanList() throws Exception {
        String id = issueId(device);
        String viewer = bearer(login(createUser(defaultTenantId(), Roles.TENANT_VIEWER, false), TEST_PASSWORD));

        issue(viewer, device, packageId, null).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/devices/{dk}/ota-upgrades/{id}/cancel", device.deviceKey(), id)
                .header(HttpHeaders.AUTHORIZATION, viewer)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/devices/{dk}/ota-upgrades", device.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(id));
        assertThat(row(id)).containsEntry("state", "NOTIFIED");
    }

    @Test
    void shadowModeTenantAdminCanIssue() throws Exception {
        String otherAdmin = bearer(login(createUser(defaultTenantId(), Roles.TENANT_ADMIN, false), TEST_PASSWORD));

        issue(otherAdmin, device, packageId, null).andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("NOTIFIED"))
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.expiresAt").isNotEmpty());
    }
}
