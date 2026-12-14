package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 影子经网关下发（V0.4-D spec 8）：修改期望值（RESEND）按子设备当前在线来源选路由；网关 {@code login} 触发的上线补发
 * （RECONNECT）经该网关；{@code up/sub/shadow} 来的 {@code get}（FORCE）经该网关回复、直连的 get 走直连，不看在线状态。
 * 经网关的条目带完整 topic {@code down/sub/shadow}，文档末尾加子设备 deviceKey。
 */
class GatewayShadowIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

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
        insertProperty(child.productKey(), "powerLimit", "有功限值", "INT", "%", 0.0, 100.0, null, null);
        jdbc.update("update product_property set writable = true where identifier = 'powerLimit' "
                + "and product_id = (select id from product where product_key = ?)", child.productKey());
        jdbc.update("update device set gateway_device_id = (select id from device where device_key = ?) "
                + "where device_key = ?", gw.deviceKey(), child.deviceKey());
        identityCache.evict(child.deviceKey());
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

    private String gatewayShadowTopic() {
        return "conduit/" + gw.productKey() + "/" + gw.deviceKey() + "/down/sub/shadow";
    }

    private Map<String, String> viaGatewayAttrs(String kind) {
        return Map.of("gateway", gw.deviceKey(), "gatewayProductKey", gw.productKey(),
                "topic", "conduit/" + gw.productKey() + "/" + gw.deviceKey() + "/up/sub/" + kind);
    }

    private void patchDesired(int value) throws Exception {
        mvc.perform(patch("/api/v1/devices/{dk}/shadow/desired", child.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"desired\":{\"powerLimit\":" + value + "}}"))
                .andExpect(status().isOk());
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

    private static void assertViaGateway(DownlinkCommand c, String topic, String childKey, int powerLimit)
            throws Exception {
        assertThat(c.kind()).isEqualTo(DownlinkCommand.Kind.SHADOW);
        assertThat(c.fullTopic()).isEqualTo(topic);
        JsonNode doc = JSON.readTree(c.payload());
        assertThat(doc.get("desired").get("powerLimit").asInt()).isEqualTo(powerLimit);
        assertThat(doc.get("deviceKey").asText()).isEqualTo(childKey);
    }

    @Test
    void desiredChangeRoutesViaCurrentGateway() throws Exception {
        presence.apply(child.deviceKey(), true, System.currentTimeMillis(), "",
                PresenceStore.viaGateway(gw.deviceKey()));

        patchDesired(60);

        List<DownlinkCommand> down = downlinkFor(child.deviceKey());
        assertThat(down).hasSize(1);
        assertViaGateway(down.getFirst(), gatewayShadowTopic(), child.deviceKey(), 60);
    }

    @Test
    void desiredChangeToUnboundChildStillOnlineViaOldGatewayGoesDirect() throws Exception {
        presence.apply(child.deviceKey(), true, System.currentTimeMillis(), "",
                PresenceStore.viaGateway(gw.deviceKey()));
        jdbc.update("update device set gateway_device_id = null where device_key = ?", child.deviceKey());
        identityCache.evict(child.deviceKey());

        patchDesired(50);

        assertThat(downlinkFor(child.deviceKey())).singleElement().satisfies(c -> {
            assertThat(c.fullTopic()).isNull();
            assertThat(JSON.readTree(c.payload()).has("deviceKey")).isFalse();
        });
    }

    @Test
    void gatewayLoginTriggersReconnectViaGateway() throws Exception {
        // 离线时修改只保存；网关 login 后上线补发经该网关
        mvc.perform(patch("/api/v1/devices/{dk}/shadow/desired", child.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"desired\":{\"powerLimit\":40}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dispatch").value("DEVICE_OFFLINE"));
        assertThat(downlinkFor(child.deviceKey())).isEmpty();

        bus.publish(new RawMessage(null, child.deviceKey(), MessageType.PRESENCE_CONNECTED, new byte[0],
                System.currentTimeMillis(), viaGatewayAttrs("login")));
        drain();

        List<DownlinkCommand> down = downlinkFor(child.deviceKey());
        assertThat(down).hasSize(1);
        assertViaGateway(down.getFirst(), gatewayShadowTopic(), child.deviceKey(), 40);
    }

    @Test
    void shadowGetViaGatewayRepliesViaGateway() throws Exception {
        // 在线状态显示直连，get 却从网关来：按 get 的来源回复
        presence.apply(child.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        patchDesired(70);
        assertThat(downlinkFor(child.deviceKey())).singleElement()
                .satisfies(c -> assertThat(c.fullTopic()).isNull());
        // 直连那次下发刚发生，get 节流 5 秒内同一版本不再下发：把上次下发时间推早
        jdbc.update("update device_shadow set last_sent_at = now() - interval '1 minute' "
                + "where device_id = (select id from device where device_key = ?)", child.deviceKey());

        bus.publish(new RawMessage(null, child.deviceKey(), MessageType.SHADOW,
                "{\"method\":\"get\"}".getBytes(StandardCharsets.UTF_8), System.currentTimeMillis(),
                viaGatewayAttrs("shadow")));
        drain();

        List<DownlinkCommand> down = downlinkFor(child.deviceKey());
        assertThat(down).hasSize(2);
        assertViaGateway(down.get(1), gatewayShadowTopic(), child.deviceKey(), 70);
    }

    @Test
    void directShadowGetRepliesDirectEvenWhenOnlineViaGateway() throws Exception {
        presence.apply(child.deviceKey(), true, System.currentTimeMillis(), "",
                PresenceStore.viaGateway(gw.deviceKey()));
        patchDesired(80);
        jdbc.update("update device_shadow set last_sent_at = now() - interval '1 minute' "
                + "where device_id = (select id from device where device_key = ?)", child.deviceKey());

        bus.publish(new RawMessage(child.productKey(), child.deviceKey(), MessageType.SHADOW,
                "{\"method\":\"get\"}".getBytes(StandardCharsets.UTF_8), System.currentTimeMillis(), Map.of()));
        drain();

        List<DownlinkCommand> down = downlinkFor(child.deviceKey());
        assertThat(down).hasSize(2);
        assertThat(down.get(1).fullTopic()).isNull();
        assertThat(JSON.readTree(down.get(1).payload()).has("deviceKey")).isFalse();
    }
}
