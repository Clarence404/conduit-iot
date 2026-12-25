package dev.conduit.server.forward;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.conduit.common.message.MessageType;
import dev.conduit.server.alarm.DeviceScopeCache;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.forward.sender.ForwardSender;
import dev.conduit.server.rules.runtime.CheckpointTap;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.system.ForwardDispatchMapper;
import dev.conduit.server.webhook.NetworkRules;
import dev.conduit.server.webhook.WebhookCrypto;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.util.unit.DataSize;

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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;

/** 数据转发的管理、写入与发送（V0.7-B 第二批）：HTTP 方式对着本机接收端；Kafka 与 MQTT 的收发见各自的发送器测试。 */
class ForwardIT extends IntegrationTestBase {

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.now().plusSeconds(5).truncatedTo(ChronoUnit.MILLIS);

        private void advance(Duration d) {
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

    private record Received(Map<String, String> headers, String body) {
    }

    @MockitoSpyBean
    NetworkRules rules;
    @Autowired
    ForwardDispatchMapper mapper;
    @Autowired
    WebhookCrypto crypto;
    @Autowired
    List<ForwardSender> senders;
    @Autowired
    DeviceScopeCache scopes;
    @Autowired
    ObjectMapper json;
    @Autowired
    org.springframework.transaction.support.TransactionTemplate tx;

    private final List<Received> received = new CopyOnWriteArrayList<>();
    private volatile Function<Received, Integer> respond = r -> 200;
    private final MutableClock clock = new MutableClock();
    private HttpServer server;
    private ForwardDispatcher dispatcher;
    private ForwardTap tap;
    private long tenant;
    private String admin;
    private TestDevice device;

    @BeforeEach
    void setUp() throws Exception {
        Mockito.doReturn(NetworkRules.Verdict.ALLOWED).when(rules).check(argThat(a -> a != null && a.isLoopbackAddress()));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", x -> {
            Map<String, String> headers = new java.util.HashMap<>();
            x.getRequestHeaders().forEach((k, v) -> headers.put(k, v.getFirst()));
            Received r = new Received(headers, new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            received.add(r);
            x.sendResponseHeaders(respond.apply(r), -1);
            x.close();
        });
        server.start();
        jdbc.update("update data_forward set enabled = false");
        dispatcher = dispatcher(DataSize.ofGigabytes(1));
        tap = new ForwardTap(new ForwardFilters(mapper), scopes, json);
        tenant = createTenant("fw-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        device = createDevice(tenant, "ENABLED");
        defineProperty(device.productKey(), "pac", "DOUBLE", null, null);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private ForwardDispatcher dispatcher(DataSize cap) {
        return new ForwardDispatcher(mapper, crypto, senders, new ForwardProperties(cap, Duration.ofSeconds(2), Duration.ofDays(3),
                Duration.ofDays(30), false), tx, clock, new SimpleMeterRegistry());
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/in";
    }

    private MockHttpServletResponse call(String token, HttpMethod method, String path, String body) throws Exception {
        var request = MockMvcRequestBuilders.request(method, "/api/v1/data-forwards" + path)
                .header(HttpHeaders.AUTHORIZATION, token).contentType(MediaType.APPLICATION_JSON);
        if (body != null) {
            request.content(body);
        }
        return mvc.perform(request).andReturn().getResponse();
    }

    private JsonNode ok(HttpMethod method, String path, String body) throws Exception {
        MockHttpServletResponse r = call(admin, method, path, body);
        String text = r.getContentAsString(StandardCharsets.UTF_8);
        assertThat(r.getStatus()).as(text).isBetween(200, 299);
        return text.isEmpty() ? null : json.readTree(text);
    }

    private void expect(HttpMethod method, String path, String body, int status, String code, String at) throws Exception {
        MockHttpServletResponse r = call(admin, method, path, body);
        String text = r.getContentAsString(StandardCharsets.UTF_8);
        assertThat(r.getStatus()).as(text).isEqualTo(status);
        assertThat(json.readTree(text).path("code").asText()).as(text).isEqualTo(code);
        if (at != null) {
            assertThat(json.readTree(text).path("path").asText()).as(text).isEqualTo(at);
        }
    }

    private String http(String extra) {
        return "{\"name\":\"%s\",\"type\":\"HTTP\",\"url\":\"%s\"%s}".formatted(unique("转发"), url(), extra);
    }

    private long create(String extra) throws Exception {
        return ok(HttpMethod.POST, "", http(extra)).path("forward").path("id").asLong();
    }

    /** 让规则运行时的取数旁路处理几条上报并“存档”。 */
    private void report(int count, Map<String, Object> values) {
        tap = new ForwardTap(new ForwardFilters(mapper), scopes, json);
        CheckpointTap.Session s = tap.open();
        for (int i = 0; i < count; i++) {
            s.accept(new DeviceEvent("1-" + i, tenant, device.productKey(), device.deviceKey(), MessageType.PROPERTY,
                    1_700_000_000_000L + i, 1, values, false));
        }
        s.prepare().accept(jdbc);
        s.clear();
    }

    private List<Map<String, Object>> rows(long id) {
        return jdbc.queryForList("select * from data_forward_batch where forward_id = ? order by id", id);
    }

    private JsonNode view(long id) throws Exception {
        return ok(HttpMethod.GET, "/" + id, null);
    }

    /** 从上报到送达：报文、签名、条数统计；送达后只留记录。 */
    @Test
    void deliversReportedData() throws Exception {
        JsonNode created = ok(HttpMethod.POST, "", http(",\"authorization\":\"Bearer abc\",\"productKey\":\"%s\",\"properties\":[\"pac\"]"
                .formatted(device.productKey())));
        long id = created.path("forward").path("id").asLong();
        report(3, Map.of("pac", 0.0, "secretPoint", 7));
        assertThat(view(id).path("pending").asInt()).isEqualTo(3);
        assertThat(view(id).path("health").asText()).isEqualTo("UNUSED");
        assertThat(dispatcher.runOnce()).isEqualTo(1);

        Received r = received.getFirst();
        JsonNode body = json.readTree(r.body());
        assertThat(body.path("event").asText()).isEqualTo("telemetry").isEqualTo(r.headers().get("X-conduit-event"));
        assertThat(body.path("tenant").asText()).isEqualTo(tenantCode(tenant));
        assertThat(body.path("id").asText()).isEqualTo(rows(id).getFirst().get("uid").toString());
        assertThat(body.path("records")).hasSize(3);
        assertThat(body.path("records").get(0).toString()).isEqualTo(("{\"deviceKey\":\"%s\",\"deviceName\":\"test device\","
                + "\"productKey\":\"%s\",\"ts\":1700000000000,\"values\":{\"pac\":0.0}}").formatted(device.deviceKey(), device.productKey()));
        assertThat(r.headers()).containsEntry("Authorization", "Bearer abc");
        assertThat(r.headers().get("X-conduit-signature")).isEqualTo(WebhookCrypto.signature(created.path("secret").asText(), null,
                Long.parseLong(r.headers().get("X-conduit-timestamp")), r.body()));

        assertThat(rows(id).getFirst()).containsEntry("status", "SENT").containsEntry("body", null).containsEntry("records", 3);
        JsonNode v = view(id);
        assertThat(v.path("sent").asInt()).isEqualTo(3);
        assertThat(v.path("pending").asInt()).isZero();
        assertThat(v.path("health").asText()).isEqualTo("NORMAL");
        assertThat(ok(HttpMethod.GET, "/" + id + "/stats", null).get(0).path("sent").asInt()).isEqualTo(3);
        JsonNode batch = ok(HttpMethod.GET, "/" + id + "/batches", null).path("items").get(0);
        assertThat(batch.path("available").asBoolean()).isFalse();
        expect(HttpMethod.POST, "/" + id + "/batches/" + batch.path("id").asLong() + "/resend", null, 409, "FORWARD_BATCH_STATE", null);
    }

    /** 失败按间隔重试且编号、数据不变；连续失败转为异常，恢复后全部补发。 */
    @Test
    void retriesBreaksAndRecovers() throws Exception {
        long id = create("");
        for (int i = 0; i < 12; i++) {
            report(1, Map.of("pac", i));
        }
        respond = r -> 503;
        dispatcher.runOnce();
        assertThat(received).hasSizeBetween(10, 12);
        assertThat(view(id).path("health").asText()).isEqualTo("ABNORMAL");
        assertThat(view(id).path("lastHttpStatus").asInt()).isEqualTo(503);
        int before = received.size();
        clock.advance(Duration.ofSeconds(30));
        dispatcher.runOnce();
        assertThat(received).as("未到试探时刻").hasSize(before);
        clock.advance(Duration.ofMinutes(3));
        dispatcher.runOnce();
        assertThat(received).as("只试一批").hasSize(before + 1);

        respond = r -> 200;
        clock.advance(Duration.ofMinutes(30));
        assertThat(dispatcher.runOnce()).isEqualTo(1);
        dispatcher.runOnce();
        assertThat(rows(id)).allMatch(r -> "SENT".equals(r.get("status")));
        assertThat(received.stream().map(Received::body).distinct()).as("重试的正文不变").hasSize(12);
        assertThat(view(id).path("sent").asInt()).isEqualTo(12);
    }

    /** 对方只拒绝某一批：试满 10 次记失败、不挡别的；数据还在，可以查看与重新发送。 */
    @Test
    void rejectedBatchFailsAloneAndCanBeResent() throws Exception {
        long id = create("");
        report(1, Map.of("pac", 666));
        respond = r -> r.body().contains("\"pac\":666}") ? 400 : 200;
        for (int i = 0; i < 11; i++) {
            report(1, Map.of("pac", 1));
            dispatcher.runOnce();
            clock.advance(Duration.ofHours(1));
        }
        assertThat(rows(id).getFirst()).containsEntry("status", "FAILED").containsEntry("attempts", 10);
        assertThat(rows(id).subList(1, 12)).allMatch(r -> "SENT".equals(r.get("status")));
        JsonNode failed = ok(HttpMethod.GET, "/" + id + "/batches?status=FAILED", null).path("items").get(0);
        assertThat(failed.path("available").asBoolean()).isTrue();
        long batch = failed.path("id").asLong();
        assertThat(ok(HttpMethod.GET, "/" + id + "/batches/" + batch, null).path("records").get(0).path("values").path("pac").asInt())
                .isEqualTo(666);
        assertThat(view(id).path("failed").asInt()).isEqualTo(1);

        respond = r -> 200;
        assertThat(ok(HttpMethod.POST, "/" + id + "/batches/resend-failed", null).path("count").asInt()).isEqualTo(1);
        dispatcher.runOnce();
        assertThat(rows(id).getFirst()).containsEntry("status", "SENT");
        assertThat(view(id).path("failed").asInt()).isZero();
    }

    /** 72 小时没送达记失败、数据保留；超出空间先清最早的失败数据，再丢最早的积压；过期记录删除。 */
    @Test
    void expiresTrimsAndPurges() throws Exception {
        long id = create("");
        report(1, Map.of("pac", 1));
        clock.advance(Duration.ofHours(73));
        dispatcher.clean();
        assertThat(rows(id).getFirst()).containsEntry("status", "FAILED").containsEntry("error", "EXPIRED");
        assertThat(rows(id).getFirst().get("body")).isNotNull();

        for (int i = 0; i < 4; i++) {
            report(1, Map.of("pac", 2));
        }
        long each = ((Number) rows(id).getLast().get("bytes")).longValue();
        clock.now = Instant.now().plusSeconds(5).truncatedTo(ChronoUnit.MILLIS);
        dispatcher(DataSize.ofBytes((each + ForwardDispatchMapper.ROW_OVERHEAD) * 4 + 1)).clean();
        assertThat(rows(id).getFirst().get("body")).as("先清失败的数据，记录还在").isNull();
        assertThat(rows(id)).filteredOn(r -> "PENDING".equals(r.get("status"))).hasSize(4);
        expect(HttpMethod.POST, "/" + id + "/batches/" + rows(id).getFirst().get("id") + "/resend", null, 409, "FORWARD_BATCH_STATE", null);
        dispatcher(DataSize.ofBytes((each + ForwardDispatchMapper.ROW_OVERHEAD) * 2 + 1)).clean();
        assertThat(rows(id)).extracting(r -> r.get("error")).containsExactly("EXPIRED", "BACKLOG", "BACKLOG", null, null);

        dispatcher.runOnce();
        clock.advance(Duration.ofDays(8));
        dispatcher(DataSize.ofGigabytes(1)).clean();
        assertThat(rows(id)).as("没有数据的记录 3 天后删除").isEmpty();
        report(1, Map.of("pac", 9));
        jdbc.update("update data_forward_batch set status = 'FAILED', finished_at = now() where forward_id = ?", id);
        clock.now = Instant.now().plus(Duration.ofDays(20));
        dispatcher(DataSize.ofGigabytes(1)).clean();
        assertThat(rows(id)).as("数据还在的失败记录留 30 天").hasSize(1);
        clock.advance(Duration.ofDays(11));
        dispatcher(DataSize.ofGigabytes(1)).clean();
        assertThat(rows(id)).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from data_forward_stat where forward_id = ?", Integer.class, id)).isZero();
    }

    /** 停用清空积压、之后不再取数；重新启用从新数据开始；删除连同记录。 */
    @Test
    void disableAndDelete() throws Exception {
        long id = create("");
        report(1, Map.of("pac", 1));
        assertThat(ok(HttpMethod.POST, "/" + id + "/disable", null).path("health").asText()).isEqualTo("DISABLED");
        assertThat(rows(id).getFirst()).containsEntry("status", "ABANDONED").containsEntry("body", null);
        report(1, Map.of("pac", 2));
        assertThat(rows(id)).hasSize(1);
        expect(HttpMethod.POST, "/" + id + "/batches/resend-failed", null, 409, "FORWARD_DISABLED", null);
        ok(HttpMethod.POST, "/" + id + "/enable", null);
        report(1, Map.of("pac", 3));
        dispatcher.runOnce();
        assertThat(received).hasSize(1);
        ok(HttpMethod.DELETE, "/" + id, null);
        assertThat(rows(id)).isEmpty();
        expect(HttpMethod.GET, "/" + id, null, 404, "NOT_FOUND", null);
    }

    /** 转发正在删除时存档：等删除提交后跳过，不报错（否则连累同一条流的告警）。 */
    @Test
    void deletingForwardDoesNotFailCheckpoint() throws Exception {
        long id = create("");
        CheckpointTap.Session s = tap.open();
        s.accept(new DeviceEvent("1-0", tenant, device.productKey(), device.deviceKey(), MessageType.PROPERTY, 1, 1, Map.of("p", 1), false));
        var write = s.prepare();
        CompletableFuture<Void> checkpoint;
        try (java.sql.Connection c = jdbc.getDataSource().getConnection()) {
            c.setAutoCommit(false);
            try (var st = c.createStatement()) {
                st.executeUpdate("delete from data_forward where id = " + id);
                checkpoint = CompletableFuture.runAsync(() -> write.accept(jdbc));
                Thread.sleep(300);
                assertThat(checkpoint).isNotDone();
            }
            c.commit();
            c.setAutoCommit(true);
        }
        checkpoint.get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(rows(id)).isEmpty();
    }

    /** 积压中的小批合并：条数、时间段与数据不变，发送过的不动，之后照常送达。 */
    @Test
    void mergesSmallPendingBatches() throws Exception {
        long id = create("");
        report(1, Map.of("pac", -1));
        respond = r -> 503;
        dispatcher.runOnce();
        for (int i = 0; i < 700; i++) {
            report(1, Map.of("pac", i));
        }
        dispatcher.compact();
        assertThat(rows(id)).extracting(r -> r.get("records")).as("发送过的一批单独保留").containsExactly(1, 500, 200);
        assertThat(rows(id).get(1).get("uid")).isNotEqualTo(rows(id).get(2).get("uid"));
        respond = r -> 200;
        received.clear();
        clock.advance(Duration.ofMinutes(1));
        dispatcher.runOnce();
        List<Integer> values = new java.util.ArrayList<>();
        for (Received r : received) {
            json.readTree(r.body()).path("records").forEach(x -> values.add(x.path("values").path("pac").asInt()));
        }
        assertThat(values).containsExactlyInAnyOrderElementsOf(java.util.stream.IntStream.range(-1, 700).boxed().toList());
        assertThat(view(id).path("sent").asInt()).isEqualTo(701);
        assertThat(view(id).path("pending").asInt()).isZero();
    }

    /** 正文丢失的批次记失败，不挡住后面的。 */
    @Test
    void unreadableBatchFailsAndOthersContinue() throws Exception {
        long id = create("");
        report(1, Map.of("pac", 1));
        jdbc.update("update data_forward_batch set body = null where forward_id = ?", id);
        report(1, Map.of("pac", 2));
        dispatcher.runOnce();
        assertThat(rows(id)).extracting(r -> r.get("status")).containsExactly("FAILED", "SENT");
        assertThat(rows(id).getFirst()).containsEntry("error", "BODY_LOST");
    }

    /** 两个发送器同时跑，每批只发一次。 */
    @Test
    void concurrentDispatchers() throws Exception {
        create("");
        for (int i = 0; i < 30; i++) {
            report(1, Map.of("pac", i));
        }
        ForwardDispatcher other = dispatcher(DataSize.ofGigabytes(1));
        CompletableFuture.allOf(CompletableFuture.runAsync(() -> dispatcher.runOnce()), CompletableFuture.runAsync(other::runOnce)).join();
        dispatcher.runOnce();
        assertThat(received).hasSize(30);
        assertThat(received.stream().map(r -> r.headers().get("X-conduit-delivery")).distinct()).hasSize(30);
    }

    @Test
    void testSendAndRotate() throws Exception {
        long id = create("");
        assertThat(ok(HttpMethod.POST, "/" + id + "/test", null).path("ok").asBoolean()).isTrue();
        JsonNode record = json.readTree(received.getFirst().body()).path("records").get(0);
        assertThat(record.path("test").asBoolean()).isTrue();
        assertThat(received.getFirst().headers()).containsEntry("X-conduit-event", "test");
        expect(HttpMethod.POST, "/" + id + "/test", null, 429, "WEBHOOK_TEST_TOO_FREQUENT", null);
        assertThat(rows(id)).isEmpty();
        assertThat(ok(HttpMethod.POST, "/" + id + "/rotate-secret", null).path("secret").asText()).startsWith("whsec_");
        report(1, Map.of("pac", 1));
        dispatcher.runOnce();
        assertThat(received.getLast().headers().get("X-conduit-signature")).as("过渡期双签").contains(",v1=");
    }

    /** 各方式的字段校验，未知字段与别的方式的字段都拒绝。 */
    @Test
    void validates() throws Exception {
        String kafka = "{\"name\":\"k\",\"type\":\"KAFKA\",\"servers\":\"127.0.0.1:9092\",\"tls\":false%s}";
        String mqtt = "{\"name\":\"m\",\"type\":\"MQTT\",\"servers\":\"127.0.0.1:1883\",\"tls\":false%s}";
        expect(HttpMethod.POST, "", http(",\"foo\":1"), 400, "UNKNOWN_FIELD", null);
        expect(HttpMethod.POST, "", "{\"name\":\"a\",\"type\":\"AMQP\"}", 400, "INVALID_REQUEST", "type");
        expect(HttpMethod.POST, "", http(",\"topic\":\"t\""), 400, "INVALID_REQUEST", "topic");
        expect(HttpMethod.POST, "", http(",\"properties\":[\"pac\"]"), 400, "INVALID_REQUEST", "properties");
        expect(HttpMethod.POST, "", http(",\"productKey\":\"none\""), 404, "PRODUCT_NOT_FOUND", null);
        expect(HttpMethod.POST, "", http(",\"productKey\":\"%s\",\"properties\":[\"nope\"]".formatted(device.productKey())), 400,
                "FORWARD_PROPERTY_UNKNOWN", "properties");
        expect(HttpMethod.POST, "", kafka.formatted(",\"topic\":\"a b\""), 400, "INVALID_REQUEST", "topic");
        expect(HttpMethod.POST, "", kafka.formatted(",\"topic\":\"t\",\"username\":\"u\",\"password\":\"p\""), 400, "INVALID_REQUEST", "mechanism");
        expect(HttpMethod.POST, "", kafka.formatted(",\"topic\":\"t\",\"password\":\"p\""), 400, "INVALID_REQUEST", "username");
        expect(HttpMethod.POST, "", mqtt.formatted(",\"topic\":\"a/#\""), 400, "INVALID_REQUEST", "topic");
        expect(HttpMethod.POST, "", mqtt.formatted(",\"topic\":\"a\",\"mechanism\":\"PLAIN\""), 400, "INVALID_REQUEST", "mechanism");
        expect(HttpMethod.POST, "", "{\"name\":\"m\",\"type\":\"MQTT\",\"topic\":\"a\",\"servers\":\"h:1,h:2\"}", 400, "INVALID_REQUEST", "servers");
        expect(HttpMethod.POST, "", "{\"name\":\"m\",\"type\":\"KAFKA\",\"topic\":\"a\",\"servers\":\"10.1.2.3:9092\"}", 400,
                "FORWARD_SERVER_BLOCKED", "servers");
        for (int i = 0; i < 5; i++) {
            create("");
        }
        expect(HttpMethod.POST, "", http(""), 409, "TOO_MANY_FORWARDS", null);
    }

    /** 凭据从不返回；换目标或关 TLS 必须重填，否则别人填的密码会被发到新地址。 */
    @Test
    void credentialsAreWriteOnlyAndBoundToTarget() throws Exception {
        String base = "{\"name\":\"%s\",\"type\":\"KAFKA\",\"servers\":\"%s\",\"topic\":\"t\",\"tls\":%s,\"mechanism\":\"SCRAM-SHA-512\","
                + "\"username\":\"u\",\"scope\":{\"type\":\"TENANT\"}%s}";
        String name = unique("kafka");
        MockHttpServletResponse created = call(admin, HttpMethod.POST, "", base.formatted(name, "127.0.0.1:9092", true, ",\"password\":\"s3cret-pw\""));
        String text = created.getContentAsString(StandardCharsets.UTF_8);
        assertThat(created.getStatus()).as(text).isEqualTo(201);
        assertThat(text).doesNotContain("s3cret-pw");
        JsonNode v = json.readTree(text).path("forward");
        assertThat(v.path("hasPassword").asBoolean()).isTrue();
        assertThat(json.readTree(text).path("secret").isNull()).isTrue();
        String path = "/" + v.path("id").asLong();
        String version = ",\"expectedVersion\":1";
        expect(HttpMethod.PUT, path, base.formatted(name, "127.0.0.1:9093", true, version), 400, "FORWARD_CREDENTIAL_REQUIRED", "password");
        expect(HttpMethod.PUT, path, base.formatted(name, "127.0.0.1:9092", false, version), 400, "FORWARD_CREDENTIAL_REQUIRED", "password");
        JsonNode renamed = ok(HttpMethod.PUT, path, base.formatted(name + "2", "127.0.0.1:9092", true, version));
        assertThat(renamed.path("hasPassword").asBoolean()).isTrue();
        assertThat(renamed.path("version").asInt()).isEqualTo(2);
        expect(HttpMethod.PUT, path, base.formatted(name, "127.0.0.1:9092", true, version), 409, "FORWARD_VERSION_CONFLICT", null);
        expect(HttpMethod.PUT, path, http(",\"scope\":{\"type\":\"TENANT\"},\"expectedVersion\":2"), 400, "INVALID_REQUEST", "type");
        expect(HttpMethod.POST, path + "/rotate-secret", null, 409, "FORWARD_NO_SECRET", null);
    }

    /** 只有租户管理员可用，看不到别的租户的；被引用的站点不能删除。 */
    @Test
    void accessAndIsolation() throws Exception {
        String site = unique("s");
        jdbc.update("insert into site (tenant_id, project_id, code, name) select tenant_id, id, ?, '东站' from project where tenant_id = ?",
                site, tenant);
        long id = create(",\"scope\":{\"siteCode\":\"" + site + "\"}");
        report(1, Map.of("pac", 1));
        assertThat(rows(id)).as("设备不在该站点").isEmpty();
        String viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        assertThat(call(viewer, HttpMethod.GET, "", null).getStatus()).isEqualTo(403);
        assertThat(call(bearer(loginAsPlatformAdmin()), HttpMethod.GET, "", null).getStatus()).isEqualTo(403);
        String other = bearer(login(createUser(createTenant("fx-"), Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        assertThat(call(other, HttpMethod.GET, "/" + id, null).getStatus()).isEqualTo(404);
        assertThat(json.readTree(call(other, HttpMethod.GET, "", null).getContentAsString())).isEmpty();
        var deleted = mvc.perform(MockMvcRequestBuilders.delete("/api/v1/sites/" + site).header(HttpHeaders.AUTHORIZATION, admin))
                .andReturn().getResponse();
        assertThat(deleted.getStatus()).isEqualTo(409);
        assertThat(deleted.getContentAsString(StandardCharsets.UTF_8)).contains("SCOPE_IN_USE");
    }
}
