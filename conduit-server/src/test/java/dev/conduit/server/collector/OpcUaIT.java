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

/** OPC UA 采集的平台侧：连接、点表与设备设置 → 配置下发 → 运行情况 → 试连、浏览与试读（V1.1-C）。 */
class OpcUaIT extends IntegrationTestBase {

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

    private static final String FINGERPRINT = "ab".repeat(32);

    private void savePoints() throws Exception {
        call(put("/api/v1/products/" + meter.productKey() + "/opcua-points"), """
                {"points":[{"property":"power","node":"ns=3;s=\\"{id}\\".\\"P\\"","scale":0.10},
                           {"property":"on","node":"nsu=urn:plc;i=7","scale":5}]}""").andExpect(status().isOk());
    }

    private long createServer(String name) throws Exception {
        String body = call(post(base() + "/opcua-servers"), """
                {"name":"%s","url":"opc.tcp://10.0.0.8","account":"plc1","fingerprint":"%s"}""".formatted(name, FINGERPRINT))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JSON.readTree(body).path("opcuaServers").findValues("id").getLast().asLong();
    }

    private void saveAddress(long server) throws Exception {
        call(put(base() + "/opcua-addresses"), """
                {"devices":[{"deviceKey":"%s","address":{"serverId":%d,"nodeKey":"Pump1"}}]}"""
                .formatted(meter.deviceKey(), server)).andExpect(status().isOk());
    }

    /** 采集程序已连上并报告过自己支持 OPC UA。 */
    private void collectorOnline(String rest) {
        presence.apply(gateway.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        send(gateway, "{\"method\":\"status\",\"version\":\"v\",\"program\":\"1.1\",\"features\":[\"modbus\",\"opcua\"]"
                + rest + "}");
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

    /** 配置只带用到的连接；没有设备用 OPC UA 时整段不写，旧采集程序不受影响。 */
    @Test
    void sendsTheOpcUaPartOfTheConfiguration() throws Exception {
        savePoints();
        long id = createServer("1号线");
        createServer("没人用");
        send(gateway, "{\"method\":\"get\"}");
        assertThat(sentTo(gateway).getLast().has("opcua")).isFalse();

        saveAddress(id);
        send(gateway, "{\"method\":\"get\"}");
        JsonNode opcua = sentTo(gateway).getLast().path("opcua");
        assertThat(opcua.path("servers")).hasToString("[{\"id\":" + id + ",\"url\":\"opc.tcp://10.0.0.8:4840\","
                + "\"security\":\"SIGN_AND_ENCRYPT\",\"account\":\"plc1\",\"fingerprint\":\"" + FINGERPRINT + "\"}]");
        assertThat(opcua.at("/products/0/points")).hasToString("[{\"property\":\"power\",\"propertyType\":\"DOUBLE\","
                + "\"node\":\"ns=3;s=\\\"{id}\\\".\\\"P\\\"\",\"scale\":0.1},{\"property\":\"on\",\"propertyType\":\"BOOL\","
                + "\"node\":\"nsu=urn:plc;i=7\"}]");
        assertThat(opcua.path("devices")).hasToString("[{\"deviceKey\":\"" + meter.deviceKey() + "\",\"productKey\":\""
                + meter.productKey() + "\",\"server\":" + id + ",\"nodeKey\":\"Pump1\",\"intervalSeconds\":60}]");
        String version = sentTo(gateway).getLast().path("version").asText();

        // 改连接（清空账号）也会换版本
        call(put(base() + "/opcua-servers/" + id), "{\"name\":\"1号线\",\"url\":\"opc.tcp://10.0.0.9:4841/a\",\"security\":\"NONE\"}")
                .andExpect(status().isOk());
        send(gateway, "{\"method\":\"get\",\"version\":\"" + version + "\"}");
        assertThat(sentTo(gateway).getLast().at("/opcua/servers/0")).hasToString("{\"id\":" + id
                + ",\"url\":\"opc.tcp://10.0.0.9:4841/a\",\"security\":\"NONE\"}");

        // 设备改绑到别的网关：这个网关不再采集它，那边也不会拿到别人的连接
        TestDevice other = createDevice(defaultTenantId(), "ENABLED");
        jdbc.update("update product set node_type = 'GATEWAY' where product_key = ?", other.productKey());
        jdbc.update("update device set gateway_device_id = (select id from device where device_key = ?) where device_key = ?",
                other.deviceKey(), meter.deviceKey());
        send(other, "{\"method\":\"get\"}");
        assertThat(sentTo(other).getLast().has("opcua")).isFalse();
        call(delete(base() + "/opcua-servers/" + id), null).andExpect(status().isNoContent());
    }

    @Test
    void showsServersAndReasons() throws Exception {
        savePoints();
        long id = createServer("1号线");
        saveAddress(id);
        call(get(base()), null).andExpect(jsonPath("$.features.length()").value(0))
                .andExpect(jsonPath("$.opcuaServers[0].connected").doesNotExist());
        collectorOnline(",\"servers\":[{\"id\":" + id + ",\"connected\":false,\"error\":\"SERVER_CERT_CHANGED\","
                + "\"serverCertificate\":{\"fingerprint\":\"cd\"}}],\"devices\":[{\"deviceKey\":\"" + meter.deviceKey()
                + "\",\"lastAt\":5,\"badPoints\":[\"on\"],\"pointErrors\":{\"on\":\"BAD_QUALITY\"}}]");
        call(get(base()), null).andExpect(jsonPath("$.program").value("1.1"))
                .andExpect(jsonPath("$.features[1]").value("opcua"))
                .andExpect(jsonPath("$.opcuaServers[0].deviceCount").value(1))
                .andExpect(jsonPath("$.opcuaServers[0].connected").value(false))
                .andExpect(jsonPath("$.opcuaServers[0].error").value("SERVER_CERT_CHANGED"))
                .andExpect(jsonPath("$.opcuaServers[0].serverCertificate.fingerprint").value("cd"))
                .andExpect(jsonPath("$.devices[0].opcua.nodeKey").value("Pump1"))
                .andExpect(jsonPath("$.devices[0].address").doesNotExist())
                .andExpect(jsonPath("$.devices[0].pointCount").value(2)).andExpect(jsonPath("$.devices[0].method").value("OPCUA"))
                .andExpect(jsonPath("$.devices[0].pointErrors.on").value("BAD_QUALITY"));
        call(get("/api/v1/products/" + meter.productKey() + "/opcua-servers"), null)
                .andExpect(jsonPath("$[?(@.id == " + id + ")].gatewayKey").value(gateway.deviceKey()));
        call(delete(base() + "/opcua-servers/" + id), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OPCUA_SERVER_IN_USE"));
    }

    @Test
    void testsBrowsesAndReadsThroughTheCollector() throws Exception {
        savePoints();
        long id = createServer("1号线");
        saveAddress(id);
        String test = "{\"url\":\"opc.tcp://10.0.0.8\"}";
        call(post(base() + "/opcua-tests"), test).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_OFFLINE"));
        presence.apply(gateway.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        call(post(base() + "/opcua-tests"), test).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("COLLECTOR_TOO_OLD"));
        collectorOnline("");
        String testId = started(post(base() + "/opcua-tests"), test);
        JsonNode sent = sentTo(gateway).getLast();
        assertThat(sent.path("method").asText()).isEqualTo("opcuaTest");
        assertThat(sent.path("server")).hasToString("{\"id\":0,\"url\":\"opc.tcp://10.0.0.8:4840\",\"security\":\"SIGN_AND_ENCRYPT\"}");
        call(get(base() + "/opcua-results/" + testId), null).andExpect(jsonPath("$.done").value(false));
        send(gateway, "{\"method\":\"readResult\",\"id\":\"" + testId + "\",\"error\":\"SERVER_CERT_UNTRUSTED\","
                + "\"serverCertificate\":{\"fingerprint\":\"ef\"},\"secret\":\"x\",\"done\":true}");
        call(get(base() + "/opcua-results/" + testId), null).andExpect(jsonPath("$.done").value(true))
                .andExpect(jsonPath("$.error").value("SERVER_CERT_UNTRUSTED"))
                .andExpect(jsonPath("$.serverCertificate.fingerprint").value("ef")).andExpect(jsonPath("$.secret").doesNotExist());

        started(post(base() + "/opcua-browses"), "{\"serverId\":" + id + ",\"node\":\"ns=2;s=Line\",\"offset\":500}");
        sent = sentTo(gateway).getLast();
        assertThat(sent.path("method").asText()).isEqualTo("opcuaBrowse");
        assertThat(sent.path("node").asText()).isEqualTo("ns=2;s=Line");
        assertThat(sent.path("offset").asInt()).isEqualTo(500);
        assertThat(sent.at("/server/account").asText()).isEqualTo("plc1");

        started(post(base() + "/opcua-reads"), "{\"deviceKey\":\"" + meter.deviceKey() + "\"}");
        sent = sentTo(gateway).getLast();
        assertThat(sent.path("method").asText()).isEqualTo("opcuaRead");
        assertThat(sent.path("nodeKey").asText()).isEqualTo("Pump1");
        assertThat(sent.path("points")).hasSize(2);
    }

    private String started(MockHttpServletRequestBuilder request, String body) throws Exception {
        return JSON.readTree(call(request, body).andExpect(status().isAccepted()).andReturn().getResponse()
                .getContentAsString()).path("id").asText();
    }

    /** 一个产品、一台设备只用一种采集方式。 */
    @Test
    void doesNotMixCollectionMethods() throws Exception {
        savePoints();
        String modbus = "{\"points\":[{\"property\":\"on\",\"area\":\"COIL\",\"address\":3}]}";
        String modbusPoints = "/api/v1/products/" + meter.productKey() + "/modbus-points";
        call(put(modbusPoints), modbus).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("COLLECTION_METHOD_CONFLICT"));
        call(put(modbusPoints), "{\"points\":[]}").andExpect(status().isOk());

        saveAddress(createServer("1号线"));
        call(put(base() + "/addresses"), "{\"devices\":[{\"deviceKey\":\"" + meter.deviceKey()
                + "\",\"address\":{\"host\":\"10.0.0.8\"}}]}").andExpect(jsonPath("$.devices[0].address.host").value("10.0.0.8"))
                .andExpect(jsonPath("$.devices[0].opcua").doesNotExist());
        saveAddress(jdbc.queryForObject("select max(id) from opcua_server", Long.class));
        call(get(base()), null).andExpect(jsonPath("$.devices[0].address").doesNotExist())
                .andExpect(jsonPath("$.devices[0].opcua.intervalSeconds").value(60));

        call(put("/api/v1/products/" + meter.productKey() + "/opcua-points"), "{\"points\":[]}").andExpect(status().isOk());
        call(put(modbusPoints), modbus).andExpect(status().isOk());
    }

    @Test
    void rejectsWrongInput() throws Exception {
        long id = createServer("1号线");
        for (String[] c : new String[][]{
                {"{\"name\":\"\",\"url\":\"opc.tcp://a\"}", "name"}, {"{\"name\":\"a\",\"url\":\"http://a\"}", "url"},
                {"{\"name\":\"a\",\"url\":\"opc.tcp://a:70000\"}", "url"},
                {"{\"name\":\"a\",\"url\":\"opc.tcp://a\",\"security\":\"NONE\",\"account\":\"x\"}", "account"},
                {"{\"name\":\"a\",\"url\":\"opc.tcp://a\",\"account\":\"a b\"}", "account"},
                {"{\"name\":\"a\",\"url\":\"opc.tcp://a\",\"fingerprint\":\"zz\"}", "fingerprint"}}) {
            call(post(base() + "/opcua-servers"), c[0]).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_OPCUA_SERVER")).andExpect(jsonPath("$.path").value(c[1]));
        }
        call(post(base() + "/opcua-servers"), "{\"name\":\"1号线\",\"url\":\"opc.tcp://a\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OPCUA_SERVER_NAME_EXISTS"));
        for (String node : new String[]{"", "Pump.Temp", "ns=2;x=1", "i=abc"}) {
            call(put("/api/v1/products/" + meter.productKey() + "/opcua-points"),
                    "{\"points\":[{\"property\":\"power\",\"node\":\"" + node + "\"}]}").andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_OPCUA_POINT")).andExpect(jsonPath("$.path").value("points[0].node"));
        }
        call(put(base() + "/opcua-addresses"), "{\"devices\":[{\"deviceKey\":\"" + meter.deviceKey()
                + "\",\"address\":{\"serverId\":" + (id + 1000) + "}}]}").andExpect(status().isNotFound());
        call(put(base() + "/opcua-addresses"), "{\"devices\":[{\"deviceKey\":\"" + gateway.deviceKey()
                + "\",\"address\":null}]}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("NOT_A_SUB_DEVICE"));
    }
}
