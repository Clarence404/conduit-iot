package dev.conduit.server.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.command.DownlinkCodec;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.pipeline.PipelineRunner;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 指令经网关下发（V0.4-D spec 8）：子设备经网关在线时下行条目带网关的完整 topic {@code down/sub/service}、报文加子设备
 * deviceKey，直连在线时条目与之前相同；网关 {@code up/sub/reply} 拆出的回执按子设备完成指令；子设备经网关在线时凭据轮换与
 * OTA 返回 409 SUB_DEVICE_VIA_GATEWAY，直连在线照常。
 */
class GatewayCommandIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OPEN = "{\"service\":\"setValve\",\"params\":{\"open\":true}}";

    @Autowired
    PresenceStore presence;

    @Autowired
    DownlinkBusProperties downProps;

    @Autowired
    MessageBus bus;

    @Autowired
    PipelineRunner runner;

    @Autowired
    DeviceIdentityCache identityCache;

    private String admin;
    private TestDevice gw;
    private TestDevice child;

    @BeforeEach
    void setUp() throws Exception {
        admin = bearer(loginAsAdmin());
        long tenant = defaultTenantId();
        gw = createDevice(tenant, "ENABLED");
        jdbc.update("update product set node_type = 'GATEWAY' where product_key = ?", gw.productKey());
        child = createDevice(tenant, "ENABLED");
        jdbc.update("update device set gateway_device_id = (select id from device where device_key = ?) "
                + "where device_key = ?", gw.deviceKey(), child.deviceKey());
        identityCache.evict(child.deviceKey());
        jdbc.update("insert into product_service (tenant_id, product_id, identifier, name, input_params, timeout_seconds) "
                + "select tenant_id, id, 'setValve', '设置阀门', "
                + "cast('[{\"identifier\":\"open\",\"name\":\"开关\",\"dataType\":\"BOOL\",\"required\":true}]' as jsonb), "
                + "10 from product where product_key = ?", child.productKey());
        drain();
    }

    private void drain() {
        while (runner.claimOnce() > 0) {
            // drain
        }
        while (runner.pollOnce() > 0) {
            // drain
        }
    }

    private void onlineViaGateway(TestDevice d) {
        presence.apply(d.deviceKey(), true, System.currentTimeMillis(), "", PresenceStore.viaGateway(gw.deviceKey()));
    }

    private String issue(TestDevice d) throws Exception {
        String body = mvc.perform(post("/api/v1/devices/{dk}/commands", d.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON).content(OPEN))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, "$.id");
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

    @Test
    void commandToGatewayChildUsesGatewayTopic() throws Exception {
        onlineViaGateway(child);

        String id = issue(child);

        assertThat(downlinkFor(child.deviceKey())).singleElement().satisfies(c -> {
            assertThat(c.commandId()).isEqualTo(id);
            assertThat(c.productKey()).isEqualTo(child.productKey());
            assertThat(c.fullTopic()).isEqualTo("conduit/" + gw.productKey() + "/" + gw.deviceKey()
                    + "/down/sub/service");
            JsonNode payload = JSON.readTree(c.payload());
            assertThat(payload.get("id").asText()).isEqualTo(id);
            assertThat(payload.get("service").asText()).isEqualTo("setValve");
            assertThat(payload.get("deviceKey").asText()).isEqualTo(child.deviceKey());
        });
        // 网关自身不收到以它为目标设备的条目（条目仍属于子设备）
        assertThat(downlinkFor(gw.deviceKey())).isEmpty();
    }

    @Test
    void unboundChildStillOnlineViaOldGatewayIsSentDirect() throws Exception {
        // 解绑写出的下线失败的情形：在线状态仍是「经旧网关」，设备行已没有网关 → 退回直连，不发给旧网关
        onlineViaGateway(child);
        jdbc.update("update device set gateway_device_id = null where device_key = ?", child.deviceKey());
        identityCache.evict(child.deviceKey());

        issue(child);

        assertThat(downlinkFor(child.deviceKey())).singleElement().satisfies(c -> {
            assertThat(c.fullTopic()).isNull();
            assertThat(JSON.readTree(c.payload()).has("deviceKey")).isFalse();
        });
    }

    @Test
    void commandToDirectChildUnchanged() throws Exception {
        // 已绑定的子设备当前直连在线：走直连 topic，报文不加 deviceKey
        presence.apply(child.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");

        issue(child);

        assertThat(downlinkFor(child.deviceKey())).singleElement().satisfies(c -> {
            assertThat(c.fullTopic()).isNull();
            assertThat(c.topic()).isEqualTo("down/service");
            assertThat(JSON.readTree(c.payload()).has("deviceKey")).isFalse();
        });
        // 直连条目字段集与 V0.4-D 之前相同
        assertThat(redis.opsForStream().range(downProps.streamKey(), Range.unbounded()).stream()
                .filter(r -> child.deviceKey().equals(r.getValue().get("dk")))
                .allMatch(r -> !r.getValue().containsKey("fullTopic"))).isTrue();
    }

    @Test
    void replyViaGatewayCompletesCommand() throws Exception {
        onlineViaGateway(child);
        String id = issue(child);

        // transport 拆出的 up/sub/reply：子设备 Key、网关属性，报文为直连回执（deviceKey 已去掉）
        bus.publish(new RawMessage(null, child.deviceKey(), MessageType.COMMAND_REPLY,
                ("{\"id\":\"" + id + "\",\"code\":0}").getBytes(StandardCharsets.UTF_8), System.currentTimeMillis(),
                Map.of("gateway", gw.deviceKey(), "gatewayProductKey", gw.productKey(),
                        "topic", "conduit/" + gw.productKey() + "/" + gw.deviceKey() + "/up/sub/reply")));
        drain();

        assertThat(jdbc.queryForObject("select status from device_command where id = ?", String.class, id))
                .isEqualTo("SUCCEEDED");
    }

    @Test
    void rotationRejectedWhenViaGateway() throws Exception {
        onlineViaGateway(child);

        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations", child.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SUB_DEVICE_VIA_GATEWAY"));
        assertThat(jdbc.queryForObject("select count(*) from device_credential_rotation r join device d "
                + "on d.id = r.device_id where d.device_key = ?", Integer.class, child.deviceKey())).isZero();
        assertThat(downlinkFor(child.deviceKey())).isEmpty();

        // 同一子设备改为直连在线：照常发起
        presence.apply(child.deviceKey(), true, System.currentTimeMillis() + 1000, "10.0.0.1");
        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations", child.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isCreated());
    }

    @Test
    void otaRejectedWhenViaGateway() throws Exception {
        onlineViaGateway(child);
        String body = mvc.perform(multipart("/api/v1/products/{pk}/firmware", child.productKey())
                        .file(new MockMultipartFile("file", "fw.bin", "application/octet-stream", new byte[]{1, 2, 3}))
                        .param("version", "1.2.0").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long packageId = ((Number) JsonPath.read(body, "$.id")).longValue();

        mvc.perform(post("/api/v1/devices/{dk}/ota-upgrades", child.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"packageId\":" + packageId + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SUB_DEVICE_VIA_GATEWAY"));
        assertThat(jdbc.queryForObject("select count(*) from device_ota_upgrade u join device d "
                + "on d.id = u.device_id where d.device_key = ?", Integer.class, child.deviceKey())).isZero();
    }
}
