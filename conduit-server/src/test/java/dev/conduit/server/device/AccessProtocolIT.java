package dev.conduit.server.device;

import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.util.Map;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 接入协议（V1.1-D）：产品上选的、设备实际用的、按它筛选，以及与采集点表的联动。 */
class AccessProtocolIT extends IntegrationTestBase {

    @Autowired
    PresenceStore presence;
    final long now = System.currentTimeMillis();
    String auth;

    @BeforeEach
    void login() throws Exception {
        auth = bearer(loginAsAdmin());
    }

    private ResultActions send(String method, String path, String body) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.request(method, java.net.URI.create("/api/v1" + path))
                .header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions device(TestDevice d) throws Exception {
        return mvc.perform(get("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth));
    }

    private ResultActions filter(TestDevice d, String protocol) throws Exception {
        return mvc.perform(get("/api/v1/devices").param("productKey", d.productKey()).param("protocol", protocol)
                .header(HttpHeaders.AUTHORIZATION, auth));
    }

    private void choose(TestDevice d, String protocol) throws Exception {
        send("PUT", "/products/" + d.productKey(), "{\"name\":\"p\",\"protocol\":\"" + protocol + "\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.protocol").value(protocol));
    }

    @Test
    void productProtocolDefaultsToMqttAndIsKeptWhenOmitted() throws Exception {
        send("POST", "/products", "{\"name\":\"缺省\"}").andExpect(jsonPath("$.protocol").value("MQTT"));
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        choose(d, "HTTP");
        send("PUT", "/products/" + d.productKey(), "{\"name\":\"p2\"}").andExpect(jsonPath("$.protocol").value("HTTP"));
        send("PUT", "/products/" + d.productKey(), "{\"name\":\"p\",\"protocol\":\"FTP\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.path").value("protocol"));
    }

    @Test
    void gatewayAlwaysUsesMqtt() throws Exception {
        send("POST", "/products", "{\"name\":\"网关\",\"nodeType\":\"GATEWAY\",\"protocol\":\"HTTP\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.path").value("protocol"));
        send("POST", "/products", "{\"name\":\"网关\",\"nodeType\":\"GATEWAY\"}")
                .andExpect(jsonPath("$.protocol").value("MQTT"));
    }

    /** 没连过的显示产品选的；连过的按实际，离线后也保留；与产品不同不影响任何功能，只是两个字段不一样。 */
    @Test
    void deviceShowsWhatItActuallyUsedLast() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        choose(d, "HTTP");
        device(d).andExpect(jsonPath("$.protocol").value(nullValue()))
                .andExpect(jsonPath("$.productProtocol").value("HTTP"));
        filter(d, "HTTP").andExpect(jsonPath("$.items[*].deviceKey").value(contains(d.deviceKey())));

        presence.apply(d.deviceKey(), true, now, "");
        device(d).andExpect(jsonPath("$.protocol").value("MQTT"));
        presence.apply(d.deviceKey(), false, now + 1, "");
        device(d).andExpect(jsonPath("$.online").value(false)).andExpect(jsonPath("$.protocol").value("MQTT"));
        filter(d, "HTTP").andExpect(jsonPath("$.total").value(0));
        filter(d, "mqtt").andExpect(jsonPath("$.total").value(1));
        filter(d, "x").andExpect(status().isBadRequest());

        presence.applyDataBatch(Map.of(d.deviceKey(), new PresenceStore.DataSeen(now + 60_000, "http", now + 120_000)));
        device(d).andExpect(jsonPath("$.protocol").value("HTTP"));
    }

    @Test
    void collectedDevicesShowTheProductsProtocol() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        presence.applyData(d.deviceKey(), now, PresenceStore.viaGateway("gw-1"));
        device(d).andExpect(jsonPath("$.protocol").value("MQTT"));
        choose(d, "MODBUS");
        device(d).andExpect(jsonPath("$.protocol").value("MODBUS"));
    }

    @Test
    void savingAPointTableSelectsTheProtocolAndBlocksChangingIt() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        String product = "/products/" + d.productKey();
        send("POST", product + "/properties", "{\"identifier\":\"p\",\"name\":\"压力\",\"dataType\":\"DOUBLE\"}")
                .andExpect(status().is2xxSuccessful());
        send("PUT", product + "/opcua-points", "{\"points\":[{\"property\":\"p\",\"node\":\"ns=2;s={id}.P\"}]}")
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1" + product).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.protocol").value("OPCUA"));
        send("PUT", product, "{\"name\":\"p\",\"protocol\":\"MQTT\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("COLLECTION_METHOD_CONFLICT"));
        send("PUT", product + "/opcua-points", "{\"points\":[]}").andExpect(status().isOk());
        choose(d, "MQTT");
    }
}
