package dev.conduit.server.collector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.pipeline.PipelineRunner;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Modbus 采集的平台侧：点表与地址 → 配置下发与版本 → 运行情况 → 试读（V1.1-B）。 */
class CollectorIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    MessageBus bus;
    @Autowired
    PipelineRunner runner;
    @Autowired
    DownlinkBusProperties downlink;
    @Autowired
    PresenceStore presence;

    String auth;
    TestDevice gateway;
    TestDevice meter;

    @BeforeEach
    void setUp() throws Exception {
        auth = bearer(loginAsAdmin());
        gateway = createDevice(defaultTenantId(), "ENABLED");
        jdbc.update("update product set node_type = 'GATEWAY' where product_key = ?", gateway.productKey());
        meter = createDevice(defaultTenantId(), "ENABLED");
        jdbc.update("update device set gateway_device_id = (select id from device where device_key = ?) where device_key = ?",
                gateway.deviceKey(), meter.deviceKey());
        for (String p : new String[]{"power:DOUBLE", "on:BOOL"}) {
            String[] s = p.split(":");
            call(post("/api/v1/products/" + meter.productKey() + "/properties"),
                    "{\"identifier\":\"" + s[0] + "\",\"name\":\"" + s[0] + "\",\"dataType\":\"" + s[1] + "\"}")
                    .andExpect(status().isCreated());
        }
        drain();
    }

    private void drain() {
        while (runner.pollOnce() > 0) {
            // 处理到读空
        }
    }

    private ResultActions call(MockHttpServletRequestBuilder request, String body) throws Exception {
        return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON)
                .content(body == null ? "" : body));
    }

    private String base() {
        return "/api/v1/devices/" + gateway.deviceKey() + "/collector";
    }

    private void savePoints() throws Exception {
        call(put("/api/v1/products/" + meter.productKey() + "/modbus-points"), """
                {"points":[{"property":"power","area":"HOLDING_REGISTER","address":10,"dataType":"INT32","byteOrder":"CDAB","scale":0.10},
                           {"property":"on","area":"COIL","address":3}]}""").andExpect(status().isOk());
    }

    private void saveAddress() throws Exception {
        call(put(base() + "/addresses"), "{\"devices\":[{\"deviceKey\":\"" + meter.deviceKey()
                + "\",\"address\":{\"host\":\"10.0.0.8\",\"unitId\":5}}]}").andExpect(status().isOk());
    }

    /** 采集程序发一条报文，由流水线处理。 */
    private void send(TestDevice from, String payload) {
        bus.publish(new RawMessage(from.productKey(), from.deviceKey(), MessageType.COLLECTOR,
                payload.getBytes(StandardCharsets.UTF_8), System.currentTimeMillis(), Map.of()));
        drain();
    }

    /** 发给某个网关的全部报文。 */
    private List<JsonNode> sentTo(TestDevice d) {
        return redis.<String, String>opsForStream().range(downlink.streamKey(), Range.unbounded()).stream()
                .map(r -> r.getValue()).filter(v -> d.deviceKey().equals(v.get("dk")))
                .map(v -> {
                    assertThat(v).containsEntry("topic", "down/collector").containsEntry("kind", "COLLECTOR");
                    try {
                        return JSON.readTree(v.get("payload"));
                    } catch (java.io.IOException e) {
                        throw new AssertionError(e);
                    }
                }).toList();
    }

    @Test
    void sendsTheConfigurationOnlyWhenItDiffers() throws Exception {
        savePoints();
        saveAddress();
        assertThat(sentTo(gateway)).extracting(n -> n.path("method").asText()).containsOnly("changed");

        send(gateway, "{\"method\":\"get\",\"version\":null}");
        JsonNode config = sentTo(gateway).getLast();
        assertThat(config.path("products").toString()).isEqualTo("[{\"productKey\":\"" + meter.productKey()
                + "\",\"codec\":\"standard-json\",\"points\":[{\"property\":\"power\",\"propertyType\":\"DOUBLE\","
                + "\"area\":\"HOLDING_REGISTER\",\"address\":10,\"type\":\"INT32\",\"byteOrder\":\"CDAB\",\"scale\":0.1},"
                + "{\"property\":\"on\",\"propertyType\":\"BOOL\",\"area\":\"COIL\",\"address\":3}]}]");
        assertThat(config.path("devices").toString()).isEqualTo("[{\"deviceKey\":\"" + meter.deviceKey()
                + "\",\"productKey\":\"" + meter.productKey() + "\",\"host\":\"10.0.0.8\",\"port\":502,\"framing\":\"TCP\","
                + "\"unitId\":5,\"intervalSeconds\":60}]");
        String version = config.path("version").asText();
        int count = sentTo(gateway).size();
        send(gateway, "{\"method\":\"get\",\"version\":\"" + version + "\"}");
        assertThat(sentTo(gateway)).hasSize(count);

        // 不经采集页面的改动（删掉测点、停用设备）也会让版本变化
        call(delete("/api/v1/products/" + meter.productKey() + "/properties/on"), null).andExpect(status().isNoContent());
        send(gateway, "{\"method\":\"get\",\"version\":\"" + version + "\"}");
        assertThat(sentTo(gateway).getLast().at("/products/0/points").size()).isOne();
        jdbc.update("update device set status = 'DISABLED' where device_key = ?", meter.deviceKey());
        send(gateway, "{\"method\":\"get\",\"version\":\"" + version + "\"}");
        assertThat(sentTo(gateway).getLast().path("devices")).isEmpty();
    }

    @Test
    void showsWhatTheCollectorReports() throws Exception {
        savePoints();
        saveAddress();
        send(gateway, "{\"method\":\"status\",\"version\":\"old\",\"pendingBytes\":12,\"droppedBytes\":0,\"devices\":[{\"deviceKey\":\""
                + meter.deviceKey() + "\",\"online\":false,\"lastAt\":5,\"error\":\"TIMEOUT\",\"badPoints\":[\"on\"]},"
                + "{\"deviceKey\":\"someone-else\",\"online\":true}]}");
        call(get(base()), null).andExpect(status().isOk()).andExpect(jsonPath("$.reportedVersion").value("old"))
                .andExpect(jsonPath("$.reportedAt").isNumber()).andExpect(jsonPath("$.pendingBytes").value(12))
                .andExpect(jsonPath("$.devices.length()").value(1))
                .andExpect(jsonPath("$.devices[0].address.host").value("10.0.0.8"))
                .andExpect(jsonPath("$.devices[0].pointCount").value(2))
                .andExpect(jsonPath("$.devices[0].error").value("TIMEOUT"))
                .andExpect(jsonPath("$.devices[0].badPoints[0]").value("on"));
        call(put(base() + "/addresses"), "{\"devices\":[{\"deviceKey\":\"" + meter.deviceKey() + "\",\"address\":null}]}")
                .andExpect(jsonPath("$.devices[0].address").doesNotExist());
    }

    @Test
    void testReadGoesThroughTheCollectorAndBack() throws Exception {
        savePoints();
        String request = "{\"deviceKey\":\"" + meter.deviceKey() + "\",\"address\":{\"host\":\"10.0.0.9\"},"
                + "\"points\":[{\"property\":\"power\",\"area\":\"INPUT_REGISTER\",\"address\":1,\"dataType\":\"INT16\"}]}";
        call(post(base() + "/test-reads"), request).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_OFFLINE"));
        presence.apply(gateway.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        String id = JSON.readTree(call(post(base() + "/test-reads"), request).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString()).path("id").asText();
        JsonNode sent = sentTo(gateway).getLast();
        assertThat(sent.path("id").asText()).isEqualTo(id);
        assertThat(sent.at("/device/host").asText()).isEqualTo("10.0.0.9");
        assertThat(sent.at("/points/0/area").asText()).isEqualTo("INPUT_REGISTER");

        call(get(base() + "/test-reads/" + id), null).andExpect(jsonPath("$.done").value(false));
        // 别的网关不能替它回复，没登记过的 id 也不收
        String result = "{\"method\":\"readResult\",\"id\":\"%s\",\"points\":[{\"property\":\"power\",\"raw\":7,\"value\":7}]}";
        send(meter, result.formatted(id));
        send(gateway, result.formatted("t-unknown"));
        call(get(base() + "/test-reads/" + id), null).andExpect(jsonPath("$.done").value(false));
        call(get(base() + "/test-reads/t-unknown"), null).andExpect(status().isNotFound());
        send(gateway, result.formatted(id));
        call(get(base() + "/test-reads/" + id), null).andExpect(jsonPath("$.done").value(true))
                .andExpect(jsonPath("$.points[0].value").value(7));
    }

    @Test
    void rejectsWrongInput() throws Exception {
        call(put("/api/v1/products/" + meter.productKey() + "/modbus-points"),
                "{\"points\":[{\"property\":\"power\",\"area\":\"HOLDING_REGISTER\",\"address\":0}]}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_MODBUS_POINT"))
                .andExpect(jsonPath("$.path").value("points[0].dataType"));
        call(put(base() + "/addresses"), "{\"devices\":[{\"deviceKey\":\"" + gateway.deviceKey() + "\",\"address\":null}]}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("NOT_A_SUB_DEVICE"));
        call(get("/api/v1/devices/" + meter.deviceKey() + "/collector"), null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("NOT_A_GATEWAY"));
        long dead = redis.opsForStream().size("conduit:stream:dead");
        send(gateway, "{\"method\":\"other\"}");
        assertThat(redis.opsForStream().size("conduit:stream:dead")).isEqualTo(dead + 1);
    }
}
