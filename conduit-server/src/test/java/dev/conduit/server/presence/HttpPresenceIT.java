package dev.conduit.server.presence;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.pipeline.PipelineRunner;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP 设备在 server 侧的行为（V1.1-A）：上报即在线、超时离线（按产品设置）、又用 MQTT 连上后不受影响、不能下发；
 * 以及 transport 用的内部校验接口。
 */
class HttpPresenceIT extends IntegrationTestBase {

    @Autowired
    MessageBus bus;
    @Autowired
    PipelineRunner runner;
    @Autowired
    PresenceStore presence;
    @Autowired
    HttpPresenceSweeper sweeper;
    @Value("${conduit.internal.token}")
    String internalToken;

    final long now = System.currentTimeMillis();
    String auth;

    @BeforeEach
    void setUp() throws Exception {
        auth = bearer(loginAsAdmin());
        redis.delete(PresenceStore.HTTP_DEADLINES);
        drain();
    }

    private void drain() {
        while (runner.pollOnce() > 0) {
            // 处理到读空
        }
    }

    private void report(TestDevice d, long receivedAt) {
        report(d, receivedAt, "http");
    }

    private void report(TestDevice d, long receivedAt, String via) {
        bus.publish(new RawMessage(d.productKey(), d.deviceKey(), MessageType.PROPERTY,
                ("{\"ts\":" + receivedAt + ",\"params\":{\"t\":1.5}}").getBytes(StandardCharsets.UTF_8), receivedAt,
                Map.of("via", via)));
        drain();
    }

    private Presence state(TestDevice d) {
        return presence.get(d.deviceKey()).orElseThrow();
    }

    @Test
    void goesOfflineOnlyAfterTheProductsTimeout() throws Exception {
        TestDevice quick = createDevice(defaultTenantId(), "ENABLED");
        TestDevice patient = createDevice(defaultTenantId(), "ENABLED");
        jdbc.update("update product set http_offline_minutes = 60 where product_key = ?", patient.productKey());
        report(quick, now - 11 * 60_000);
        report(patient, now - 11 * 60_000);
        assertThat(state(quick).online()).isTrue();
        assertThat(state(quick).via()).isEqualTo("http");

        assertThat(sweeper.sweep()).isEqualTo(1);
        drain();

        assertThat(state(quick).online()).isFalse();
        assertThat(state(patient).online()).isTrue();
        assertThat(sweeper.sweep()).isZero();

        report(quick, now);
        assertThat(state(quick).online()).isTrue();
        assertThat(sweeper.sweep()).isZero();
    }

    /** CoAP 与 HTTP 规则相同；换着用时跟着改，不会停在旧的那种。 */
    @Test
    void coapDevicesFollowTheSameRules() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        report(d, now - 12 * 60_000);
        report(d, now - 11 * 60_000, "coap");
        assertThat(state(d).via()).isEqualTo("coap");
        mvc.perform(get("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.protocol").value("COAP"));
        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations", d.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEVICE_HTTP_ONLY"));
        assertThat(sweeper.sweep()).isEqualTo(1);
        drain();
        assertThat(state(d).online()).isFalse();
    }

    /** 期间改用 MQTT 连上：以连接为准，HTTP 的超时不能把它改成离线。 */
    @Test
    void mqttConnectionWinsOverHttpTimeout() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        report(d, now - 11 * 60_000);
        presence.apply(d.deviceKey(), true, now, "10.0.0.1");
        sweeper.sweep();
        drain();
        assertThat(state(d).online()).isTrue();
        assertThat(state(d).via()).isEqualTo("direct");
    }

    @Test
    void nothingCanBeSentToAnHttpDevice() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        report(d, now);
        mvc.perform(post("/api/v1/devices/{dk}/commands", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"service\":\"x\",\"params\":{}}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEVICE_HTTP_ONLY"));
        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations", d.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DEVICE_HTTP_ONLY"));
        mvc.perform(get("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.online").value(true)).andExpect(jsonPath("$.onlineVia").value("http"));
    }

    @Test
    void productSettingIsValidatedAndKeptWhenOmitted() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        String url = "/api/v1/products/" + d.productKey();
        mvc.perform(put(url).header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"水位计\",\"httpOfflineMinutes\":30}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.httpOfflineMinutes").value(30));
        mvc.perform(put(url).header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"水位计\"}"))
                .andExpect(jsonPath("$.httpOfflineMinutes").value(30));
        mvc.perform(put(url).header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"水位计\",\"httpOfflineMinutes\":0}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.path").value("httpOfflineMinutes"));
    }

    @Test
    void internalEndpointVerifiesDeviceSecrets() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        TestDevice disabled = createDevice(defaultTenantId(), "DISABLED");
        mvc.perform(verify(internalToken, d.deviceKey(), d.secret())).andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value("allow"))
                .andExpect(jsonPath("$.productKey").value(d.productKey()));
        mvc.perform(verify(internalToken, d.deviceKey(), "bad")).andExpect(jsonPath("$.result").value("deny"));
        mvc.perform(verify(internalToken, disabled.deviceKey(), disabled.secret()))
                .andExpect(jsonPath("$.result").value("deny"));
        mvc.perform(verify("bad", d.deviceKey(), d.secret())).andExpect(status().isUnauthorized());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder verify(String token, String key,
                                                                                             String secret) {
        return post("/internal/device/auth").header("X-Conduit-Internal-Token", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"deviceKey\":\"" + key + "\",\"secret\":\"" + secret + "\"}");
    }
}
