package dev.conduit.server.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.command.CommandDispatch;
import dev.conduit.common.command.CommandDispatch.Outcome;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.command.CommandReplyParser.Reply;
import dev.conduit.server.pipeline.PipelineRunner;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 指令状态全链路（V0.4-A1 spec 5.3、6.5、6.6）：发送报告与回执经真实上行总线和流水线改写 PostgreSQL 中的记录，
 * 超时清扫与保留期清理直接调用 {@link CommandSweeper}（测试期间停掉其后台线程，使每一步都确定）。
 * 覆盖：正常往返、超时后晚到回执、PENDING 宽限期、NOT_SENT 被回执或 SENT 报告推翻、伪造他人指令 id 与已删除设备、
 * 服务定义改名 / 删除后回执仍生效、SENT 报告与回执并发、90 天清理。
 */
@ExtendWith(OutputCaptureExtension.class)
class CommandLifecycleIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    MessageBus bus;

    @Autowired
    PipelineRunner runner;

    @Autowired
    CommandSweeper sweeper;

    @Autowired
    CommandStatusUpdater updater;

    TestDevice device;

    @BeforeEach
    void setUp() {
        sweeper.stop();
        device = createDevice(defaultTenantId(), "ENABLED");
        drainPending();
    }

    @AfterEach
    void restartSweeper() {
        sweeper.start();
    }

    /** 清掉之前测试遗留的待处理消息。 */
    private void drainPending() {
        while (runner.claimOnce() > 0) {
            // keep draining
        }
        while (runner.pollOnce() > 0) {
            // keep draining
        }
    }

    private static OffsetDateTime odt(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    /** 直接写库建一条指令（服务 setValve、参数 {"open":true}），返回指令 id。 */
    private String insertCommand(TestDevice d, String status, Instant expiresAt, Instant createdAt) {
        String id = CommandIds.next();
        jdbc.update("insert into device_command (id, tenant_id, device_id, device_key, product_key, service, params, "
                        + "status, created_at, expires_at) "
                        + "select ?, d.tenant_id, d.id, d.device_key, ?, 'setValve', cast('{\"open\":true}' as jsonb), ?, ?, ? "
                        + "from device d where d.device_key = ?",
                id, d.productKey(), status, odt(createdAt), odt(expiresAt), d.deviceKey());
        return id;
    }

    private String insertCommand(TestDevice d, String status, Instant expiresAt) {
        return insertCommand(d, status, expiresAt, Instant.now());
    }

    private Map<String, Object> row(String id) {
        return jdbc.queryForMap("select status, failure_reason, late_reply, reply_code, reply_message, "
                + "reply_data::text as reply_data, sent_at, finished_at, service, params::text as params "
                + "from device_command where id = ?", id);
    }

    private String publishReply(TestDevice d, String json) {
        return bus.publish(new RawMessage(d.productKey(), d.deviceKey(), MessageType.COMMAND_REPLY,
                json.getBytes(StandardCharsets.UTF_8), System.currentTimeMillis(), Map.of()));
    }

    private String publishDispatch(TestDevice d, String commandId, Outcome outcome, String reason, long at) {
        return bus.publish(CommandDispatch.toMessage(d.productKey(), d.deviceKey(), commandId, outcome, reason, at));
    }

    private void process() {
        while (runner.pollOnce() > 0) {
            // 处理完本测试发布的全部消息
        }
    }

    private Optional<String> deadReason(String originalId) {
        return redis.opsForStream().range("test:dead", Range.unbounded()).stream()
                .filter(r -> originalId.equals(r.getValue().get("originalId")))
                .map(MapRecord::getValue)
                .map(v -> (String) v.get("reason"))
                .findFirst();
    }

    @Test
    void pendingToSentToSucceededKeepsReplyDataAsIs() throws Exception {
        Instant now = Instant.now();
        String id = insertCommand(device, "PENDING", now.plusSeconds(60));

        publishDispatch(device, id, Outcome.SENT, null, now.toEpochMilli());
        process();
        Map<String, Object> sent = row(id);
        assertThat(sent.get("status")).isEqualTo("SENT");
        assertThat(sent.get("sent_at")).isNotNull();
        assertThat(sent.get("finished_at")).isNull();

        String data = "{\"valve\":\"closed\",\"n\":[1,2.5],\"nested\":{\"ok\":true}}";
        publishReply(device, "{\"id\":\"" + id + "\",\"code\":0,\"message\":\"ok\",\"data\":" + data + "}");
        process();
        Map<String, Object> done = row(id);
        assertThat(done.get("status")).isEqualTo("SUCCEEDED");
        assertThat(done.get("reply_code")).isEqualTo(0);
        assertThat(done.get("reply_message")).isEqualTo("ok");
        assertThat(JSON.readTree((String) done.get("reply_data"))).isEqualTo(JSON.readTree(data));
        assertThat(done.get("late_reply")).isEqualTo(false);
        assertThat(done.get("finished_at")).isNotNull();

        // 重复回执不改变任何字段
        publishReply(device, "{\"id\":\"" + id + "\",\"code\":5}");
        process();
        assertThat(row(id)).isEqualTo(done);
    }

    @Test
    void sentIsSweptToTimedOutAndLateReplySucceeds() {
        String id = insertCommand(device, "SENT", Instant.now().minusSeconds(1));

        sweeper.runOnce();
        Map<String, Object> timedOut = row(id);
        assertThat(timedOut.get("status")).isEqualTo("TIMED_OUT");
        assertThat(timedOut.get("failure_reason")).isNull();
        assertThat(timedOut.get("finished_at")).isNotNull();

        publishReply(device, "{\"id\":\"" + id + "\",\"code\":0}");
        process();
        Map<String, Object> done = row(id);
        assertThat(done.get("status")).isEqualTo("SUCCEEDED");
        assertThat(done.get("late_reply")).isEqualTo(true);
    }

    @Test
    void pendingWithinGraceIsKeptThenTimedOutThenRewrittenBySentAndReply() {
        Instant now = Instant.now();
        String withinGrace = insertCommand(device, "PENDING", now.minusSeconds(5));
        Instant expired = now.minusSeconds(40);
        String pastGrace = insertCommand(device, "PENDING", expired);

        sweeper.runOnce();
        assertThat(row(withinGrace).get("status")).isEqualTo("PENDING");
        Map<String, Object> timedOut = row(pastGrace);
        assertThat(timedOut.get("status")).isEqualTo("TIMED_OUT");
        assertThat(timedOut.get("failure_reason")).isEqualTo("NO_DISPATCH_REPORT");

        // 积压的发送报告晚到：发出时刻在过期之前 → SENT，原因清空
        publishDispatch(device, pastGrace, Outcome.SENT, null, expired.minusSeconds(1).toEpochMilli());
        process();
        Map<String, Object> sent = row(pastGrace);
        assertThat(sent.get("status")).isEqualTo("SENT");
        assertThat(sent.get("failure_reason")).isNull();
        assertThat(sent.get("sent_at")).isNotNull();
        assertThat(sent.get("finished_at")).isNull();

        publishReply(device, "{\"id\":\"" + pastGrace + "\",\"code\":0}");
        process();
        assertThat(row(pastGrace).get("status")).isEqualTo("SUCCEEDED");
    }

    @Test
    void timedOutAfterSentIgnoresLaterDispatchReports() {
        Instant now = Instant.now();
        String id = insertCommand(device, "PENDING", now.plusSeconds(60));
        publishDispatch(device, id, Outcome.SENT, null, now.toEpochMilli());
        process();
        jdbc.update("update device_command set expires_at = ? where id = ?", odt(now.minusSeconds(1)), id);
        sweeper.runOnce();
        Map<String, Object> swept = row(id);
        assertThat(swept.get("status")).isEqualTo("TIMED_OUT");
        assertThat(swept.get("sent_at")).isNotNull();

        // 曾报告已发出：NOT_SENT 不能把它判为「确定没执行」，重复的 SENT 报告也不把它拉回 SENT
        publishDispatch(device, id, Outcome.NOT_SENT, "NO_SUBSCRIBER", now.toEpochMilli());
        publishDispatch(device, id, Outcome.SENT, null, now.minusSeconds(2).toEpochMilli());
        process();

        assertThat(row(id)).isEqualTo(swept);
    }

    @Test
    void sentReportAfterExpiryIsRecordedAsTimedOutWithSentAt() {
        Instant expires = Instant.now().minusSeconds(3);
        String id = insertCommand(device, "PENDING", expires);

        publishDispatch(device, id, Outcome.SENT, null, expires.plusMillis(1).toEpochMilli());
        process();

        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo("TIMED_OUT");
        assertThat(r.get("sent_at")).isNotNull();
        assertThat(r.get("finished_at")).isNotNull();
    }

    @Test
    void takeoverUnknownTimesOutPending() {
        String id = insertCommand(device, "PENDING", Instant.now().minusSeconds(1));

        publishDispatch(device, id, Outcome.UNKNOWN, "TAKEOVER_UNKNOWN", System.currentTimeMillis());
        process();

        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo("TIMED_OUT");
        assertThat(r.get("failure_reason")).isEqualTo("TAKEOVER_UNKNOWN");
    }

    @Test
    void replyOverturnsNotSentAndIsLoggedAsWarning(CapturedOutput output) {
        String id = insertCommand(device, "PENDING", Instant.now().plusSeconds(60));

        publishDispatch(device, id, Outcome.NOT_SENT, "NO_SUBSCRIBER", System.currentTimeMillis());
        process();
        Map<String, Object> notSent = row(id);
        assertThat(notSent.get("status")).isEqualTo("NOT_SENT");
        assertThat(notSent.get("failure_reason")).isEqualTo("NO_SUBSCRIBER");

        publishReply(device, "{\"id\":\"" + id + "\",\"code\":0}");
        process();
        Map<String, Object> done = row(id);
        assertThat(done.get("status")).isEqualTo("SUCCEEDED");
        assertThat(done.get("late_reply")).isEqualTo(true);
        assertThat(done.get("failure_reason")).isNull();
        assertThat(output.getAll()).contains("overturned NOT_SENT", id, "NO_SUBSCRIBER");
    }

    @Test
    void sentReportOverturnsNotSentThenReplySucceeds(CapturedOutput output) {
        // NOT_SENT 先到（认领重发时设备已断开，或多个消费者乱序），之后到达的 SENT 证据把它改回 SENT
        Instant now = Instant.now();
        String id = insertCommand(device, "PENDING", now.plusSeconds(60));

        publishDispatch(device, id, Outcome.NOT_SENT, "NO_SUBSCRIBER", now.toEpochMilli());
        process();
        assertThat(row(id).get("status")).isEqualTo("NOT_SENT");

        publishDispatch(device, id, Outcome.SENT, null, now.minusMillis(500).toEpochMilli());
        process();
        Map<String, Object> sent = row(id);
        assertThat(sent.get("status")).isEqualTo("SENT");
        assertThat(sent.get("failure_reason")).isNull();
        assertThat(sent.get("sent_at")).isNotNull();
        assertThat(sent.get("finished_at")).isNull();
        assertThat(output.getAll()).contains("Command dispatch report overturned NOT_SENT", id, "NO_SUBSCRIBER");

        publishReply(device, "{\"id\":\"" + id + "\",\"code\":0}");
        process();
        Map<String, Object> done = row(id);
        assertThat(done.get("status")).isEqualTo("SUCCEEDED");
        // 回执到达时源为 SENT：按惯例不算晚到
        assertThat(done.get("late_reply")).isEqualTo(false);
        assertThat(done.get("finished_at")).isNotNull();
    }

    @Test
    void replyWithAnotherDevicesCommandIdIsDeadLetteredAndChangesNothing() {
        String id = insertCommand(device, "PENDING", Instant.now().plusSeconds(60));
        Map<String, Object> before = row(id);
        TestDevice sameTenant = createDevice(defaultTenantId(), "ENABLED");
        TestDevice otherTenant = createDevice(createTenant("cmd-"), "ENABLED");

        String forged = publishReply(sameTenant, "{\"id\":\"" + id + "\",\"code\":0}");
        String crossTenant = publishReply(otherTenant, "{\"id\":\"" + id + "\",\"code\":0}");
        String forgedDispatch = publishDispatch(sameTenant, id, Outcome.NOT_SENT, "NO_SUBSCRIBER", 1L);
        process();

        assertThat(deadReason(forged)).contains("UNKNOWN_COMMAND");
        assertThat(deadReason(crossTenant)).contains("UNKNOWN_COMMAND");
        assertThat(deadReason(forgedDispatch)).contains("UNKNOWN_COMMAND");
        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    void replyForADeletedDevicesCommandIsDeadLettered() {
        String id = insertCommand(device, "PENDING", Instant.now().plusSeconds(60));
        publishDispatch(device, id, Outcome.SENT, null, System.currentTimeMillis());
        process(); // 身份因此进入缓存；随后只删库不清缓存，模拟缓存尚未过期

        jdbc.update("delete from device where device_key = ?", device.deviceKey());
        assertThat(jdbc.queryForObject("select count(*) from device_command where id = ?", Integer.class, id)).isZero();

        String reply = publishReply(device, "{\"id\":\"" + id + "\",\"code\":0}");
        process();

        assertThat(deadReason(reply)).contains("UNKNOWN_COMMAND");
    }

    @Test
    void invalidReplyIsDeadLetteredAndChangesNothing() {
        String id = insertCommand(device, "SENT", Instant.now().plusSeconds(60));
        Map<String, Object> before = row(id);

        String bad = publishReply(device, "{\"id\":\"" + id + "\",\"code\":\"0\"}");
        process();

        assertThat(deadReason(bad)).contains("INVALID_REPLY");
        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    void serviceRenamedOrDeletedAfterIssueStillAcceptsReply() {
        jdbc.update("insert into product_service (tenant_id, product_id, identifier, name, input_params, timeout_seconds) "
                + "select tenant_id, id, 'setValve', '设置阀门', cast('[]' as jsonb), 10 from product where product_key = ?",
                device.productKey());
        String id = insertCommand(device, "PENDING", Instant.now().plusSeconds(60));

        jdbc.update("update product_service set identifier = 'setValveV2', name = '改名后的阀门' "
                + "where product_id = (select id from product where product_key = ?)", device.productKey());
        publishDispatch(device, id, Outcome.SENT, null, System.currentTimeMillis());
        process();
        jdbc.update("delete from product_service where product_id = (select id from product where product_key = ?)",
                device.productKey());
        publishReply(device, "{\"id\":\"" + id + "\",\"code\":0}");
        process();

        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo("SUCCEEDED");
        assertThat(r.get("service")).isEqualTo("setValve");
        assertThat((String) r.get("params")).contains("\"open\"");
    }

    @Test
    void concurrentSentReportAndReplyEndSucceeded() throws Exception {
        long tenantId = defaultTenantId();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 20; i++) {
                String id = insertCommand(device, "PENDING", Instant.now().plusSeconds(60));
                CountDownLatch start = new CountDownLatch(1);
                CompletableFuture<Boolean> sent = CompletableFuture.supplyAsync(() -> {
                    await(start);
                    return updater.applyDispatch(tenantId, device.deviceKey(),
                            new CommandDispatch.Parsed(id, Outcome.SENT, null, System.currentTimeMillis()));
                }, pool);
                CompletableFuture<Boolean> reply = CompletableFuture.supplyAsync(() -> {
                    await(start);
                    return updater.applyReply(tenantId, device.deviceKey(), new Reply(id, 0, null, null));
                }, pool);
                start.countDown();

                assertThat(sent.get(10, TimeUnit.SECONDS)).isTrue();
                assertThat(reply.get(10, TimeUnit.SECONDS)).isTrue();
                assertThat(row(id).get("status")).as("round %d", i).isEqualTo("SUCCEEDED");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void recordsOlderThanRetentionArePurged() {
        Instant now = Instant.now();
        String old = insertCommand(device, "SUCCEEDED", now.minus(Duration.ofDays(91)), now.minus(Duration.ofDays(91)));
        String recent = insertCommand(device, "SUCCEEDED", now.minus(Duration.ofDays(89)), now.minus(Duration.ofDays(89)));

        sweeper.purgeExpired();

        assertThat(jdbc.queryForObject("select count(*) from device_command where id = ?", Integer.class, old)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from device_command where id = ?", Integer.class, recent))
                .isEqualTo(1);
    }
}
