package dev.conduit.server.alarm.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.IntNode;
import dev.conduit.server.alarm.AlarmProperties;
import dev.conduit.server.alarm.AlarmRule;
import dev.conduit.server.alarm.AlarmWriter;
import dev.conduit.server.alarm.RuleParams.Comparator;
import dev.conduit.server.alarm.RuleParams.ThresholdParams;
import dev.conduit.server.alarm.RuleType;
import dev.conduit.server.alarm.Severity;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.AlarmNotifyMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 告警邮件发件箱（V0.5-B spec 5.1、5.2）：开启立即发送；同一（规则，设备）窗口内的后续事件合并为窗口结束时的一封合并邮件；
 * SMTP 故障期间的事件最终只以一封反映最终状态的合并邮件送达；第 8 次失败后 FAILED；两个发送器并发每行只发一次；
 * 没有通道时不认领。发送器用可调的时钟驱动，测试不等待真实时间。通道用记录调用的假实现，另有一个用例经 Mailpit 容器走真实 SMTP。
 */
class AlarmNotificationSenderIT extends IntegrationTestBase {

    private static final long T1 = 1_800_000_000_000L;
    private static final Duration WINDOW = Duration.ofMinutes(10);

    @Autowired
    AlarmWriter writer;
    @Autowired
    AlarmNotifyMapper mapper;
    @Autowired
    AlarmRecipients recipients;
    @Autowired
    PlatformTransactionManager txManager;

    private TransactionTemplate tx;
    private long tenant;
    private long productId;
    private long deviceId;
    private String deviceKey;
    private AlarmRule rule;
    private String ops;
    private MutableClock clock;
    private FakeChannel channel;
    private long at = T1;

    /** 可前进的时钟，起点比数据库 now() 稍晚，运行时写入的 PENDING 行立即到期。 */
    static final class MutableClock extends Clock {
        private volatile Instant now = Instant.now().plusSeconds(5).truncatedTo(ChronoUnit.MILLIS);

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

    /** 一封记录下来的邮件。 */
    record Sent(List<String> to, String subject, String body) {
    }

    /** 记录调用的假通道；{@code failing} 为 true 时抛异常模拟 SMTP 故障。 */
    static final class FakeChannel implements AlarmNotificationChannel {
        final List<Sent> sent = new CopyOnWriteArrayList<>();
        volatile boolean failing;

        @Override
        public String key() {
            return "fake";
        }

        @Override
        public void send(List<String> to, String subject, String body) {
            if (failing) {
                throw new IllegalStateException("smtp down for ops@example.test");
            }
            sent.add(new Sent(List.copyOf(to), subject, body));
        }
    }

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(txManager);
        tenant = createTenant("ans-");
        TestDevice d = createDevice(tenant, "ENABLED");
        deviceKey = d.deviceKey();
        deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, deviceKey);
        productId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, d.productKey());
        ops = unique("ops") + "@example.test";
        long ruleId = jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params, extra_emails)
                values (?, ?, '绕组温度过高', 'THRESHOLD', 'CRITICAL',
                        '{"property":"oilTemp","op":"GT","value":90,"durationMinutes":3}'::jsonb, ARRAY[?]) returning id
                """, Long.class, tenant, productId, ops);
        rule = new AlarmRule(ruleId, tenant, productId, d.productKey(), null, null, "绕组温度过高", RuleType.THRESHOLD,
                Severity.CRITICAL, true, new ThresholdParams("oilTemp", Comparator.GT, IntNode.valueOf(90), 3, 0),
                List.of(ops), 1);
        clock = new MutableClock();
        channel = new FakeChannel();
    }

    private AlarmNotificationSender sender(AlarmNotificationChannel ch) {
        AlarmProperties defaults = AlarmProperties.defaults();
        AlarmProperties props = new AlarmProperties(defaults.rulePoll(), defaults.deviceCacheTtl(),
                defaults.notifyPoll(), WINDOW, defaults.reconcileInterval(), defaults.retention());
        return new AlarmNotificationSender(mapper, recipients, ch, props, clock, tx, "");
    }

    private void open(long device) {
        long t = ++at;
        TenantContext.runAs(tenant, () -> tx.executeWithoutResult(s -> writer.open(
                "alarm:" + rule.id() + ":" + device + ":OPENED:" + t, rule, device, t, "93", "绕组温度 93 ℃ > 90 ℃")));
    }

    private void open() {
        open(deviceId);
    }

    private void recover() {
        long t = ++at;
        TenantContext.runAs(tenant, () -> tx.executeWithoutResult(s -> writer.recover(
                "alarm:" + rule.id() + ":" + deviceId + ":RECOVERED:" + t, rule, deviceId, t, "85", null)));
    }

    /** 反复执行发送轮直到某轮没有认领到任何行（发件箱里也可能有其他测试留下的行）。 */
    private static void drain(AlarmNotificationSender s) {
        for (int i = 0; i < 50 && s.runOnce() > 0; i++) {
            // 继续
        }
    }

    /** 发给本用例另填邮箱的邮件。 */
    private List<Sent> mine(FakeChannel ch) {
        return ch.sent.stream().filter(m -> m.to().contains(ops)).toList();
    }

    private List<Map<String, Object>> rows() {
        return jdbc.queryForList("select * from alarm_notification where rule_id = ? and device_id = ? order by id",
                rule.id(), deviceId);
    }

    private long count(String event, String status) {
        return rows().stream().filter(r -> event.equals(r.get("event")) && status.equals(r.get("status"))).count();
    }

    @Test
    void openedSentImmediately() {
        AlarmNotificationSender s = sender(channel);
        open();
        drain(s);
        List<Sent> mails = mine(channel);
        assertThat(mails).hasSize(1);
        assertThat(mails.getFirst().subject()).contains("紧急").contains("绕组温度过高").contains("开启");
        assertThat(mails.getFirst().body()).contains(deviceKey).contains("绕组温度 93 ℃ > 90 ℃");
        Map<String, Object> row = rows().getFirst();
        assertThat(row).containsEntry("event", "OPENED").containsEntry("status", "SENT").containsEntry("attempts", 1);
        assertThat(((Timestamp) row.get("sent_at")).toInstant()).isEqualTo(clock.instant());
        assertThat(row.get("last_error")).isNull();
    }

    @Test
    void flappingWithinWindowSendsOneDigest() {
        AlarmNotificationSender s = sender(channel);
        open();
        drain(s);
        Instant firstSent = clock.instant();
        for (int i = 0; i < 3; i++) {
            clock.advance(Duration.ofMinutes(1));
            recover();
            drain(s);
            open();
            drain(s);
        }
        assertThat(mine(channel)).hasSize(1);
        assertThat(count("OPENED", "MERGED")).isEqualTo(3);
        assertThat(count("RECOVERED", "MERGED")).isEqualTo(3);
        Map<String, Object> digest = rows().stream().filter(r -> "DIGEST".equals(r.get("event"))).findFirst().orElseThrow();
        assertThat(digest).containsEntry("status", "PENDING");
        assertThat(((Timestamp) digest.get("next_attempt_at")).toInstant()).isEqualTo(firstSent.plus(WINDOW));

        clock.advance(Duration.ofMinutes(5));
        drain(s);
        assertThat(mine(channel)).hasSize(1);

        clock.advance(Duration.ofMinutes(3));
        drain(s);
        List<Sent> mails = mine(channel);
        assertThat(mails).hasSize(2);
        assertThat(mails.get(1).subject()).contains("汇总").contains("绕组温度过高");
        assertThat(mails.get(1).body()).contains("开启 3 次、恢复 3 次").contains("当前状态：活跃");
        assertThat(count("DIGEST", "SENT")).isEqualTo(1);
        assertThat(rows()).filteredOn(r -> "MERGED".equals(r.get("status"))).allMatch(r -> r.get("sent_at") != null);

        // 窗口过后再无新事件：不再发信
        clock.advance(Duration.ofMinutes(30));
        drain(s);
        assertThat(mine(channel)).hasSize(2);
        // 窗口外的下一个事件立即发送
        recover();
        drain(s);
        assertThat(mine(channel)).hasSize(3);
        assertThat(mine(channel).get(2).subject()).contains("恢复");
    }

    @Test
    void smtpOutageEndsWithOneDigestOfFinalState() {
        AlarmNotificationSender s = sender(channel);
        channel.failing = true;
        open();
        drain(s);
        assertThat(rows().getFirst()).containsEntry("status", "PENDING").containsEntry("attempts", 1);
        assertThat((String) rows().getFirst().get("last_error")).doesNotContain("@");
        recover();
        drain(s);
        open();
        drain(s);
        recover();
        drain(s);
        for (int i = 0; i < 20; i++) {
            clock.advance(Duration.ofMinutes(1));
            drain(s);
        }
        assertThat(mine(channel)).isEmpty();
        channel.failing = false;
        for (int i = 0; i < 60; i++) {
            clock.advance(Duration.ofMinutes(1));
            drain(s);
        }
        List<Sent> mails = mine(channel);
        assertThat(mails).hasSize(1);
        assertThat(mails.getFirst().subject()).contains("汇总");
        assertThat(mails.getFirst().body()).contains("开启 2 次、恢复 2 次").contains("当前状态：已恢复");
        assertThat(rows()).noneMatch(r -> "PENDING".equals(r.get("status")));
    }

    @Test
    void failedAfterEightAttempts() {
        AlarmNotificationSender s = sender(channel);
        channel.failing = true;
        open();
        long[] expectedDelayMinutes = {1, 2, 4, 8, 16, 30, 30};
        for (int attempt = 1; attempt <= 8; attempt++) {
            Instant now = clock.instant();
            drain(s);
            Map<String, Object> row = rows().getFirst();
            assertThat(row).containsEntry("attempts", attempt);
            if (attempt < 8) {
                assertThat(row).containsEntry("status", "PENDING");
                assertThat(((Timestamp) row.get("next_attempt_at")).toInstant())
                        .isEqualTo(now.plus(Duration.ofMinutes(expectedDelayMinutes[attempt - 1])));
                // 未到下次尝试时刻不再认领
                drain(s);
                assertThat(rows().getFirst()).containsEntry("attempts", attempt);
                clock.advance(Duration.ofMinutes(expectedDelayMinutes[attempt - 1]));
            } else {
                assertThat(row).containsEntry("status", "FAILED");
            }
        }
        clock.advance(Duration.ofHours(2));
        drain(s);
        assertThat(rows().getFirst()).containsEntry("status", "FAILED").containsEntry("attempts", 8);
        assertThat(mine(channel)).isEmpty();
    }

    @Test
    void twoSendersDoNotDoubleSend() throws Exception {
        List<Long> devices = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            String key = unique("dk");
            devices.add(jdbc.queryForObject("""
                    insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status)
                    select tenant_id, product_id, site_id, ?, '并发设备', secret_hash, secret_salt, 'ENABLED'
                      from device where id = ? returning id
                    """, Long.class, key, deviceId));
        }
        devices.forEach(this::open);
        AlarmNotificationSender a = sender(channel);
        AlarmNotificationSender b = sender(channel);
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> runs = new ArrayList<>();
            for (AlarmNotificationSender s : List.of(a, b)) {
                runs.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    drain(s);
                    return null;
                }));
            }
            for (Future<?> f : runs) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        List<Sent> mails = mine(channel);
        assertThat(mails).hasSize(40);
        assertThat(jdbc.queryForObject("""
                select count(*) from alarm_notification where rule_id = ? and status = 'SENT' and attempts = 1
                """, Integer.class, rule.id())).isEqualTo(40);
    }

    @Test
    void noChannelLeavesPending() {
        AlarmNotificationSender s = sender(null);
        open();
        Timestamp before = (Timestamp) rows().getFirst().get("next_attempt_at");
        assertThat(s.runOnce()).isZero();
        assertThat(rows().getFirst()).containsEntry("status", "PENDING").containsEntry("attempts", 0)
                .containsEntry("next_attempt_at", before);
    }

    @Test
    void noRecipientsMarkedSent() {
        jdbc.update("update alarm_rule set extra_emails = '{}' where id = ?", rule.id());
        AlarmNotificationSender s = sender(channel);
        open();
        drain(s);
        assertThat(rows().getFirst()).containsEntry("status", "SENT").containsEntry("last_error", "NO_RECIPIENTS");
        assertThat(channel.sent).noneMatch(m -> m.body().contains(deviceKey));
    }

    @Test
    void smtpChannelDeliversViaMailpit() throws Exception {
        try (GenericContainer<?> mailpit = new GenericContainer<>(DockerImageName.parse("axllent/mailpit:v1.27.4"))
                .withExposedPorts(1025, 8025)) {
            mailpit.start();
            JavaMailSenderImpl mail = new JavaMailSenderImpl();
            mail.setHost(mailpit.getHost());
            mail.setPort(mailpit.getMappedPort(1025));
            AlarmNotificationSender s = sender(new SmtpAlarmChannel(mail, "alarm@conduit.test"));
            open();
            drain(s);
            assertThat(rows().getFirst()).containsEntry("status", "SENT");
            HttpResponse<String> resp = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                    "http://" + mailpit.getHost() + ":" + mailpit.getMappedPort(8025) + "/api/v1/messages")).build(),
                    HttpResponse.BodyHandlers.ofString());
            JsonNode messages = new ObjectMapper().readTree(resp.body()).path("messages");
            List<String> mineSubjects = new ArrayList<>();
            for (JsonNode m : messages) {
                for (JsonNode to : m.path("To")) {
                    if (ops.equals(to.path("Address").asText())) {
                        mineSubjects.add(m.path("Subject").asText());
                    }
                }
            }
            assertThat(mineSubjects).hasSize(1);
            assertThat(mineSubjects.getFirst()).contains("绕组温度过高").contains("开启");
        }
    }
}
