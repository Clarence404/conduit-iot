package dev.conduit.server.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.system.WebhookDispatchMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;

/** 推送集成测试的公共部分：本机接收端（规则替身把本机当作放行的内网）、可调时钟的发送器、造租户与告警。 */
abstract class WebhookTestBase extends IntegrationTestBase {

    static final class MutableClock extends Clock {
        volatile Instant now = Instant.now().plusSeconds(5).truncatedTo(ChronoUnit.MILLIS);

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** 接收端收到的一次请求。 */
    record Received(String path, Map<String, String> headers, String body) {
        JsonNode json() {
            try {
                return new ObjectMapper().readTree(body);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        String event() {
            return headers.get("X-conduit-event");
        }
    }

    @MockitoSpyBean
    NetworkRules rules;
    @Autowired
    WebhookDispatchMapper dispatch;
    @Autowired
    WebhookHttpClient client;
    @Autowired
    WebhookCrypto crypto;
    @Autowired
    WebhookPayloads payloads;
    @Autowired
    ObjectMapper json;

    final List<Received> received = new CopyOnWriteArrayList<>();
    volatile Function<Received, Integer> respond = r -> 200;
    MutableClock clock;
    WebhookDispatcher dispatcher;
    long tenant;
    String adminName;
    String admin;
    TestDevice device;
    long deviceId;
    long ruleId;
    private HttpServer server;

    @BeforeEach
    void baseSetUp() throws Exception {
        Mockito.doReturn(NetworkRules.Verdict.ALLOWED).when(rules).check(argThat(a -> a != null && a.isLoopbackAddress()));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", x -> {
            Map<String, String> headers = new java.util.HashMap<>();
            x.getRequestHeaders().forEach((k, v) -> headers.put(k, v.getFirst()));
            Received r = new Received(x.getRequestURI().toString(), headers,
                    new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            received.add(r);
            x.sendResponseHeaders(respond.apply(r), -1);
            x.close();
        });
        server.start();
        clock = new MutableClock();
        dispatcher = newDispatcher();
        tenant = createTenant("wh-");
        adminName = createUser(tenant, Roles.TENANT_ADMIN, false);
        admin = bearer(login(adminName, TEST_PASSWORD));
        device = createDevice(tenant, "ENABLED");
        deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, device.deviceKey());
        ruleId = jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                select ?, product_id, '油温过高', 'THRESHOLD', 'CRITICAL', '{}'::jsonb from device where id = ? returning id
                """, Long.class, tenant, deviceId);
    }

    @AfterEach
    void baseTearDown() {
        server.stop(0);
    }

    WebhookDispatcher newDispatcher() {
        return new WebhookDispatcher(dispatch, client, crypto, payloads, NetworkRulesTest.props(), clock, new SimpleMeterRegistry());
    }

    String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    MockHttpServletResponse call(String token, HttpMethod method, String path, String body) throws Exception {
        var request = MockMvcRequestBuilders.request(method, "/api/v1/webhooks" + path)
                .header(HttpHeaders.AUTHORIZATION, token).contentType(MediaType.APPLICATION_JSON);
        if (body != null) {
            request.content(body);
        }
        MockHttpServletResponse r = mvc.perform(request).andReturn().getResponse();
        r.setCharacterEncoding("UTF-8");
        return r;
    }

    JsonNode ok(MockHttpServletResponse r) throws Exception {
        String text = r.getContentAsString(StandardCharsets.UTF_8);
        assertThat(r.getStatus()).as(text).isBetween(200, 299);
        return text.isEmpty() ? null : json.readTree(text);
    }

    void expect(MockHttpServletResponse r, int status, String code) throws Exception {
        String text = r.getContentAsString(StandardCharsets.UTF_8);
        assertThat(r.getStatus()).as(text).isEqualTo(status);
        assertThat(json.readTree(text).path("code").asText()).isEqualTo(code);
    }

    /** 建一个推送，返回 {webhook, secret}。 */
    JsonNode create(String path, String extra) throws Exception {
        return ok(call(admin, HttpMethod.POST, "", "{\"name\":\"%s\",\"url\":\"%s\",\"onAlarm\":true%s}"
                .formatted(unique("推送"), url(path), extra)));
    }

    long createId(String path, String extra) throws Exception {
        return create(path, extra).path("webhook").path("id").asLong();
    }

    JsonNode view(long id) throws Exception {
        return ok(call(admin, HttpMethod.GET, "/" + id, null));
    }

    long newAlarm(String severity) {
        return jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at,
                                   recovered_at)
                select ?, ?, '油温过高', 'THRESHOLD', ?, product_id, id, 'RECOVERED', now(), now() from device where id = ?
                returning id
                """, Long.class, tenant, ruleId, severity, deviceId);
    }

    void timeline(long alarmId, String kind, String value, String message) {
        jdbc.update("insert into alarm_event (tenant_id, alarm_id, kind, at, value, message) values (?, ?, ?, now(), ?, ?)",
                tenant, alarmId, kind, value, message);
    }

    /** 新开一条告警（只写时间线开启）。 */
    long opened() {
        long id = newAlarm("CRITICAL");
        timeline(id, "OPENED", "93", "油温 93 ℃ > 90 ℃ 持续 3 分钟");
        return id;
    }

    List<Map<String, Object>> rows(long webhookId) {
        return jdbc.queryForList("select * from webhook_delivery where webhook_id = ? order by id", webhookId);
    }

    List<Received> at(String path) {
        return received.stream().filter(r -> r.path().equals(path)).toList();
    }
}
