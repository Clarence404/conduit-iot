package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.command.DownlinkCodec;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.LatestValueStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 设备影子接口（默认 shadow 授权模式）：修改后在线设备「已下发」、离线设备只保存；版本冲突 409；停用 409；
 * 不可写 400；只读用户 PATCH / resync 403、GET 200；跨租户 404；GET 给出上报值与同步状态；resync 空 409、有值版本 +1。
 * enforce 模式见 {@link ShadowApiEnforceIT}。
 */
class ShadowApiIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    PresenceStore presence;

    @Autowired
    LatestValueStore latest;

    @Autowired
    DownlinkBusProperties downProps;

    private String admin;

    @BeforeEach
    void setUp() throws Exception {
        admin = bearer(loginAsAdmin());
    }

    /** 建设备并定义可写属性 valve（ENUM 0/1）与 powerLimit（INT 0～100），以及只读属性 temp。 */
    private TestDevice device(long tenantId, boolean online) {
        TestDevice d = createDevice(tenantId, "ENABLED");
        insertProperty(d.productKey(), "valve", "阀门", "ENUM", null, null, null, null,
                "[{\"value\":0,\"label\":\"关闭\"},{\"value\":1,\"label\":\"开启\"}]");
        insertProperty(d.productKey(), "powerLimit", "有功限值", "INT", "%", 0.0, 100.0, null, null);
        insertProperty(d.productKey(), "temp", "温度", "DOUBLE", "℃", null, null, 1, null);
        jdbc.update("update product_property set writable = true where identifier in ('valve', 'powerLimit') "
                + "and product_id = (select id from product where product_key = ?)", d.productKey());
        if (online) {
            presence.apply(d.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        }
        return d;
    }

    private ResultActions patchDesired(String token, String deviceKey, String body) throws Exception {
        return mvc.perform(patch("/api/v1/devices/{dk}/shadow/desired", deviceKey)
                .header(HttpHeaders.AUTHORIZATION, token).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions getShadow(String token, String deviceKey) throws Exception {
        return mvc.perform(get("/api/v1/devices/{dk}/shadow", deviceKey).header(HttpHeaders.AUTHORIZATION, token));
    }

    private ResultActions resync(String token, String deviceKey) throws Exception {
        return mvc.perform(post("/api/v1/devices/{dk}/shadow/resync", deviceKey)
                .header(HttpHeaders.AUTHORIZATION, token));
    }

    private List<DownlinkCommand> downlinkFor(String deviceKey) {
        return redis.opsForStream().range(downProps.streamKey(), Range.unbounded()).stream()
                .map(r -> {
                    Map<String, String> fields = new LinkedHashMap<>();
                    r.getValue().forEach((k, v) -> fields.put(String.valueOf(k), String.valueOf(v)));
                    return DownlinkCodec.fromFields(fields);
                })
                .filter(c -> c.deviceKey().equals(deviceKey)).toList();
    }

    private Long shadowVersion(String deviceKey) {
        List<Long> v = jdbc.queryForList("select s.version from device_shadow s join device d on d.id = s.device_id "
                + "where d.device_key = ?", Long.class, deviceKey);
        return v.isEmpty() ? null : v.getFirst();
    }

    @Test
    void patchOnlineDevicePublishesAndOfflineDeviceOnlySaves() throws Exception {
        TestDevice on = device(defaultTenantId(), true);
        patchDesired(admin, on.deviceKey(), "{\"desired\":{\"valve\":0,\"powerLimit\":60},\"expectedVersion\":0}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.dispatch").value("SENT"))
                .andExpect(jsonPath("$.online").value(true))
                .andExpect(jsonPath("$.lastSentVersion").value(1))
                .andExpect(jsonPath("$.sendAttempts").value(1))
                .andExpect(jsonPath("$.properties.length()").value(2))
                .andExpect(jsonPath("$.properties[0].id").value("valve"))
                .andExpect(jsonPath("$.properties[0].updatedBy").value("admin"))
                .andExpect(jsonPath("$.properties[0].state").value("PENDING"))
                .andExpect(jsonPath("$.properties[0].reason").value("AWAITING_ACK"))
                .andExpect(jsonPath("$.available.length()").value(0));
        List<DownlinkCommand> down = downlinkFor(on.deviceKey());
        assertThat(down).hasSize(1);
        DownlinkCommand c = down.getFirst();
        assertThat(c.kind()).isEqualTo(DownlinkCommand.Kind.SHADOW);
        assertThat(c.topic()).isEqualTo("down/shadow");
        assertThat(c.commandId()).startsWith("s-");
        JsonNode payload = JSON.readTree(c.payload());
        assertThat(payload.get("version").asLong()).isEqualTo(1);
        assertThat(payload.get("desired")).isEqualTo(JSON.readTree("{\"valve\":0,\"powerLimit\":60}"));
        assertThat(c.expiresAt() - payload.get("ts").asLong()).isEqualTo(60_000L);

        TestDevice off = device(defaultTenantId(), false);
        patchDesired(admin, off.deviceKey(), "{\"desired\":{\"valve\":1}}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.dispatch").value("DEVICE_OFFLINE"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.reason").value("DEVICE_OFFLINE"));
        assertThat(downlinkFor(off.deviceKey())).isEmpty();
        assertThat(shadowVersion(off.deviceKey())).isEqualTo(1L);
    }

    @Test
    void versionConflictIs409AndUnchangedDoesNotBump() throws Exception {
        TestDevice d = device(defaultTenantId(), true);
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"valve\":1},\"expectedVersion\":0}").andExpect(status().isOk());
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"valve\":0},\"expectedVersion\":0}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SHADOW_VERSION_CONFLICT"));
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"valve\":1},\"expectedVersion\":1}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.dispatch").value("UNCHANGED"));
        assertThat(shadowVersion(d.deviceKey())).isEqualTo(1L);
        assertThat(downlinkFor(d.deviceKey())).hasSize(1);
    }

    @Test
    void disabledDeviceIs409AndNonWritableOrInvalidIs400() throws Exception {
        TestDevice d = device(defaultTenantId(), true);
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"temp\":20.5}}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PROPERTY_NOT_WRITABLE"));
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"nope\":1}}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PROPERTY_NOT_WRITABLE"));
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"powerLimit\":101}}").andExpect(status().isBadRequest());
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"valve\":true}}").andExpect(status().isBadRequest());
        assertThat(shadowVersion(d.deviceKey())).isNull();

        jdbc.update("update device set status = 'DISABLED' where device_key = ?", d.deviceKey());
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"valve\":1}}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEVICE_DISABLED"));
        resync(admin, d.deviceKey())
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEVICE_DISABLED"));
        assertThat(downlinkFor(d.deviceKey())).isEmpty();
    }

    @Test
    void viewerCanReadButNotWriteAndForeignDeviceIs404() throws Exception {
        TestDevice d = device(defaultTenantId(), true);
        String viewer = bearer(login(createUser(defaultTenantId(), Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        patchDesired(viewer, d.deviceKey(), "{\"desired\":{\"valve\":1}}").andExpect(status().isForbidden());
        resync(viewer, d.deviceKey()).andExpect(status().isForbidden());
        getShadow(viewer, d.deviceKey()).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.status").value("EMPTY"))
                .andExpect(jsonPath("$.reportedVisible").value(true))
                .andExpect(jsonPath("$.available.length()").value(2));
        assertThat(shadowVersion(d.deviceKey())).isNull();

        TestDevice foreign = device(createTenant("shd-"), true);
        getShadow(admin, foreign.deviceKey()).andExpect(status().isNotFound());
        patchDesired(admin, foreign.deviceKey(), "{\"desired\":{\"valve\":1}}").andExpect(status().isNotFound());
        resync(admin, foreign.deviceKey()).andExpect(status().isNotFound());
        assertThat(shadowVersion(foreign.deviceKey())).isNull();
    }

    @Test
    void getShowsReportedValuesAndSyncState() throws Exception {
        TestDevice d = device(defaultTenantId(), true);
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"valve\":1,\"powerLimit\":60}}").andExpect(status().isOk());
        jdbc.update("update device_shadow set acked_version = 1 where device_id = "
                + "(select id from device where device_key = ?)", d.deviceKey());
        latest.update(d.deviceKey(), 1_000L, Map.of("valve", 1, "powerLimit", 55));
        getShadow(admin, d.deviceKey()).andExpect(status().isOk())
                .andExpect(jsonPath("$.ackedVersion").value(1))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.reason").value("VALUE_MISMATCH"))
                .andExpect(jsonPath("$.properties[0].state").value("SYNCED"))
                .andExpect(jsonPath("$.properties[0].reported").value(1))
                .andExpect(jsonPath("$.properties[0].reportedTs").value(1000))
                .andExpect(jsonPath("$.properties[1].state").value("PENDING"))
                .andExpect(jsonPath("$.properties[1].reason").value("VALUE_MISMATCH"))
                .andExpect(jsonPath("$.dispatch").doesNotExist());

        // 属性改为只读后：状态 NOT_WRITABLE，不能再设值，但能清除
        jdbc.update("update product_property set writable = false where identifier = 'powerLimit' "
                + "and product_id = (select id from product where product_key = ?)", d.productKey());
        thingModelCacheEvict(d.productKey());
        getShadow(admin, d.deviceKey()).andExpect(jsonPath("$.properties[1].state").value("NOT_WRITABLE"))
                .andExpect(jsonPath("$.properties[1].writable").value(false))
                .andExpect(jsonPath("$.status").value("SYNCED"));
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"powerLimit\":50}}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PROPERTY_NOT_WRITABLE"));
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"powerLimit\":null}}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.properties.length()").value(1));
    }

    @Test
    void resyncEmptyIs409AndOtherwiseBumpsVersion() throws Exception {
        TestDevice d = device(defaultTenantId(), true);
        resync(admin, d.deviceKey()).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SHADOW_EMPTY"));
        patchDesired(admin, d.deviceKey(), "{\"desired\":{\"valve\":1}}").andExpect(status().isOk());
        resync(admin, d.deviceKey()).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.dispatch").value("SENT"))
                .andExpect(jsonPath("$.properties[0].desired").value(1));
        List<DownlinkCommand> down = downlinkFor(d.deviceKey());
        assertThat(down).hasSize(2);
        assertThat(JSON.readTree(down.get(1).payload()).get("version").asLong()).isEqualTo(2);
    }

    @Autowired
    dev.conduit.server.thingmodel.ThingModelCache thingModels;

    private void thingModelCacheEvict(String productKey) {
        thingModels.evict(productKey);
    }
}
