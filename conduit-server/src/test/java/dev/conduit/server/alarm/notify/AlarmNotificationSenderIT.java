package dev.conduit.server.alarm.notify;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.web.TestErrorMessages;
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
    static class FakeChannel implements AlarmNotificationChannel {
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
        return new AlarmNotificationSender(mapper, recipients, ch, props, clock, tx, "", TestErrorMessages.texts());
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

    /** 新建 n 台同产品设备（每台一个（规则，设备），各自立即发送）。 */
    private List<Long> moreDevices(int n) {
        List<Long> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(jdbc.queryForObject("""
                    insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status)
                    select tenant_id, product_id, site_id, ?, '批量设备', secret_hash, secret_salt, 'ENABLED'
                      from device where id = ? returning id
                    """, Long.class, unique("dk"), deviceId));
        }
        return out;
    }

    /** 先用正常通道处理掉发件箱里其他测试留下的到期行，避免它们排在本用例的行前面。 */
    private void clearBacklog() {
        drain(sender(new FakeChannel()));
    }

    @Test
    void batchStopsBeforeLeaseExpiresAndReleasesTheRest() {
        clearBacklog();
        moreDevices(6).forEach(this::open);
        // 慢 SMTP：每发一封耗时 1 分钟（租约 5 分钟，用满一半即停止处理本批）
        FakeChannel slow = new FakeChannel() {
            @Override
            public void send(List<String> to, String subject, String body) {
                clock.advance(Duration.ofMinutes(1));
                super.send(to, subject, body);
            }
        };
        AlarmNotificationSender a = sender(slow);
        a.runOnce();
        int first = mine(slow).size();
        assertThat(first).isEqualTo(3);
        assertThat(jdbc.queryForObject("""
                select count(*) from alarm_notification where rule_id = ? and status = 'PENDING'
                   and next_attempt_at <= ?
                """, Integer.class, rule.id(), Timestamp.from(clock.instant()))).isEqualTo(3);
        // 剩下的行已释放：另一个发送器立即接手，每行只发一次
        AlarmNotificationSender b = sender(channel);
        drain(b);
        assertThat(mine(channel)).hasSize(3);
        assertThat(jdbc.queryForObject("select count(*) from alarm_notification where rule_id = ? and status = 'SENT'"
                + " and attempts = 1", Integer.class, rule.id())).isEqualTo(6);
    }

    @Test
    void staleHolderCannotOverwriteResultOrDoubleCountAttempts() {
        clearBacklog();
        open();
        FakeChannel failing = new FakeChannel();
        failing.failing = true;
        AlarmNotificationSender b = sender(failing);
        // A 发送途中卡住超过租约：B 重新认领同一行、失败一次；之后 A 也失败，A 的结果不得写入
        FakeChannel stuck = new FakeChannel() {
            @Override
            public void send(List<String> to, String subject, String body) {
                clock.advance(AlarmNotificationSender.LEASE.plusMinutes(1));
                b.runOnce();
                throw new IllegalStateException("smtp timeout");
            }
        };
        AlarmNotificationSender a = sender(stuck);
        a.runOnce();
        Map<String, Object> row = rows().getFirst();
        assertThat(row).containsEntry("status", "PENDING").containsEntry("attempts", 1);
        // 下次尝试时刻是 B 记的退避（1 分钟），没有被 A 覆盖
        assertThat(((Timestamp) row.get("next_attempt_at")).toInstant())
                .isEqualTo(clock.instant().plus(Duration.ofMinutes(1)));

        // A 成功发出但已失去租约：不得把行记为 SENT
        jdbc.update("update alarm_notification set attempts = 0, next_attempt_at = ? where id = ?",
                Timestamp.from(clock.instant()), ((Number) row.get("id")).longValue());
        AlarmNotificationSender b2 = sender(failing);
        FakeChannel stuckOk = new FakeChannel() {
            @Override
            public void send(List<String> to, String subject, String body) {
                clock.advance(AlarmNotificationSender.LEASE.plusMinutes(1));
                b2.runOnce();
                super.send(to, subject, body);
            }
        };
        sender(stuckOk).runOnce();
        assertThat(rows().getFirst()).containsEntry("status", "PENDING").containsEntry("attempts", 1);
    }

    @Test
    void failedDecisionUsesDatabaseAttempts() {
        open();
        // 库中已失败 7 次（例如另一个实例记的），本实例认领时再失败一次即 FAILED
        jdbc.update("update alarm_notification set attempts = 7 where rule_id = ? and device_id = ?", rule.id(), deviceId);
        channel.failing = true;
        sender(channel).runOnce();
        assertThat(rows().getFirst()).containsEntry("status", "FAILED").containsEntry("attempts", 8);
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

    /** 建一个启用、已填邮箱、开着告警邮件的本租户只读用户（被指派人），返回 {用户 id, 邮箱}。 */
    private Object[] assignee() {
        String username = createUser(tenant, dev.conduit.server.auth.Roles.TENANT_VIEWER, false);
        String email = unique("assignee") + "@example.test";
        jdbc.update("update app_user set email = ?, display_name = '张工', alarm_email_enabled = true where username = ?",
                email, username);
        return new Object[]{userId(username), email};
    }

    /** 本用例设备最新一条告警。 */
    private long latestAlarm() {
        return jdbc.queryForObject("select max(id) from alarm where device_id = ?", Long.class, deviceId);
    }

    /** 直接写一行指派邮件的发件箱（与 AlarmWorkflowService 写的形状相同：rule_id 为空、收件人固定）。 */
    private long assignedRow(long userId, String note) {
        return jdbc.queryForObject("""
                insert into alarm_notification (tenant_id, alarm_id, rule_id, device_id, event, status, attempts,
                                                recipient_user_id, assigned_by_name, assign_note)
                values (?, ?, null, ?, 'ASSIGNED', 'PENDING', 0, ?, '李主管', ?) returning id
                """, Long.class, tenant, latestAlarm(), deviceId, userId, note);
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("select * from alarm_notification where id = ?", id);
    }

    private List<Sent> assignedMails(FakeChannel ch) {
        return ch.sent.stream().filter(m -> m.subject().startsWith("[告警指派]")).toList();
    }

    @Test
    void assignedRowSentOnlyToAssignee() {
        AlarmNotificationSender s = sender(channel);
        open();
        drain(s);
        assertThat(mine(channel)).hasSize(1);
        Object[] u = assignee();
        // 同一（规则，设备）10 分钟内刚发过开启邮件：指派邮件仍立即发送，不合并
        clock.advance(Duration.ofMinutes(1));
        long id = assignedRow((Long) u[0], "请今天到现场");
        drain(s);
        List<Sent> mails = assignedMails(channel);
        assertThat(mails).hasSize(1);
        assertThat(mails.getFirst().to()).containsExactly((String) u[1]);
        assertThat(mails.getFirst().subject()).isEqualTo("[告警指派] 绕组温度过高 · test device");
        assertThat(mails.getFirst().body()).contains("被指派人：张工").contains("指派人：李主管").contains("备注：请今天到现场")
                .contains(deviceKey);
        assertThat(row(id)).containsEntry("status", "SENT").containsEntry("attempts", 1);
        assertThat(row(id).get("last_error")).isNull();
        assertThat(rows()).noneMatch(r -> "DIGEST".equals(r.get("event")));
        assertThat(jdbc.queryForObject("select count(*) from alarm_notification where device_id = ? and event = 'DIGEST'",
                Integer.class, deviceId)).isZero();
        // 指派邮件不计入合并窗口的「上一封」：窗口仍从开启邮件起算
        assertThat(mapper.lastSent(rule.id(), deviceId)).isNotNull();
        assertThat(mine(channel)).hasSize(1);
    }

    @Test
    void assignedRowNotAbsorbedByDigest() {
        AlarmNotificationSender s = sender(channel);
        open();
        drain(s);
        clock.advance(Duration.ofMinutes(1));
        recover();
        drain(s);
        assertThat(count("RECOVERED", "MERGED")).isEqualTo(1);
        Object[] u = assignee();
        long id = assignedRow((Long) u[0], null);
        channel.failing = true;
        drain(s);
        assertThat(row(id)).containsEntry("status", "PENDING").containsEntry("attempts", 1);
        channel.failing = false;
        clock.advance(Duration.ofMinutes(10));
        drain(s);
        // 合并邮件只报告开启 / 恢复，不吸收、不计入正在退避的指派行
        List<Sent> digests = mine(channel).stream().filter(m -> m.subject().contains("汇总")).toList();
        assertThat(digests).hasSize(1);
        assertThat(digests.getFirst().body()).contains("开启 0 次、恢复 1 次");
        assertThat(row(id)).containsEntry("status", "SENT").containsEntry("attempts", 2);
        assertThat(assignedMails(channel)).hasSize(1);
        assertThat(assignedMails(channel).getFirst().to()).containsExactly((String) u[1]);
        assertThat(assignedMails(channel).getFirst().body()).doesNotContain("备注");
    }

    @Test
    void assignedRowRechecksRecipient() {
        AlarmNotificationSender s = sender(channel);
        open();
        drain(s);
        // 另一个本租户用户能收这台设备的告警邮件：指派行若按开启邮件计算收件人就会发给他
        assignee();
        List<java.util.function.Consumer<Object[]>> breakers = List.of(
                u -> jdbc.update("update app_user set alarm_email_enabled = false where id = ?", u[0]),
                u -> jdbc.update("update app_user set email = '  ' where id = ?", u[0]),
                u -> jdbc.update("update app_user set status = 'DISABLED' where id = ?", u[0]),
                u -> jdbc.update("update tenant set status = 'DISABLED' where id = ?", tenant));
        for (java.util.function.Consumer<Object[]> breaker : breakers) {
            Object[] u = assignee();
            long id = assignedRow((Long) u[0], "备注");
            breaker.accept(u);
            int before = channel.sent.size();
            drain(s);
            assertThat(row(id)).containsEntry("status", "SENT").containsEntry("last_error", "NO_RECIPIENTS");
            assertThat(channel.sent.subList(before, channel.sent.size()))
                    .noneMatch(m -> m.body().contains(deviceKey));
        }
        assertThat(assignedMails(channel)).isEmpty();
    }

    @Test
    void assignedRowForClosedAlarmNotMailed() {
        AlarmNotificationSender s = sender(channel);
        open();
        drain(s);
        Object[] u = assignee();
        long id = assignedRow((Long) u[0], "请今天到现场");
        // 指派后、邮件发出前告警被手工关闭：提醒已无意义，不发
        jdbc.update("""
                update alarm set status = 'RECOVERED', recovered_at = now(), acked_at = now(), closed_at = now(),
                                 closed_by_name = '李主管' where id = ?
                """, latestAlarm());
        drain(s);
        assertThat(row(id)).containsEntry("status", "SENT").containsEntry("last_error", "NO_RECIPIENTS");
        assertThat(assignedMails(channel)).isEmpty();
        assertThat(channel.sent).noneMatch(m -> m.to().contains((String) u[1]));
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

    /** 用户按自己的界面语言、另填邮箱按规则创建人的界面语言；一种语言一封，不同语言分开发送。 */
    @Test
    void mailLanguageFollowsEachRecipient() {
        String english = createUser(tenant, Roles.TENANT_ADMIN, false);
        String chinese = createUser(tenant, Roles.TENANT_ADMIN, false);
        jdbc.update("update app_user set email = username || '@example.test', locale = 'en' where username = ?", english);
        jdbc.update("update app_user set email = username || '@example.test' where username = ?", chinese);
        AlarmNotificationSender s = sender(channel);

        jdbc.update("update alarm_rule set created_by_name = ? where id = ?", english, rule.id());
        open();
        drain(s);
        assertThat(channel.sent.stream().filter(m -> m.body().contains(deviceKey)).toList()).hasSize(2)
                .anySatisfy(m -> {
                    assertThat(m.to()).containsExactlyInAnyOrder(english + "@example.test", ops);
                    assertThat(m.subject()).startsWith("[Critical] Alarm opened: ");
                    assertThat(m.body()).contains("Severity: Critical");
                })
                .anySatisfy(m -> {
                    assertThat(m.to()).containsExactly(chinese + "@example.test");
                    assertThat(m.subject()).startsWith("[紧急] 告警开启：");
                });

        // 创建人不在本租户（同名账号属于别的租户）或已删除：另填邮箱按中文
        String outsider = createUser(createTenant("ans-other-"), Roles.TENANT_ADMIN, false);
        jdbc.update("update app_user set locale = 'en' where username = ?", outsider);
        jdbc.update("update alarm_rule set created_by_name = ? where id = ?", outsider, rule.id());
        assertThat(mapper.ruleCreatorLocale(rule.id())).isNull();
        jdbc.update("update alarm_rule set created_by_name = 'gone' where id = ?", rule.id());
        assertThat(mapper.ruleCreatorLocale(rule.id())).isNull();
    }

    /** 一种语言的收件人一直被拒收：另一种语言照常收到；整条每轮只记一次失败。 */
    @Test
    void rejectedLanguageGroupDoesNotBlockTheOther() {
        for (String locale : List.of("en", "zh-CN")) {
            String user = createUser(tenant, Roles.TENANT_ADMIN, false);
            jdbc.update("update app_user set email = username || '@example.test', locale = ? where username = ?", locale, user);
        }
        for (String rejected : List.of("Alarm opened", "告警开启")) {
            FakeChannel partial = new FakeChannel() {
                @Override
                public void send(List<String> to, String subject, String body) {
                    if (subject.contains(rejected)) {
                        throw new IllegalStateException("550 rejected");
                    }
                    super.send(to, subject, body);
                }
            };
            jdbc.update("delete from alarm_notification where rule_id = ?", rule.id());
            jdbc.update("delete from alarm where rule_id = ?", rule.id());
            open();
            drain(sender(partial));
            assertThat(partial.sent.stream().filter(m -> m.body().contains(deviceKey))).as(rejected).hasSize(1);
            assertThat(rows().getFirst()).containsEntry("status", "PENDING").containsEntry("attempts", 1);
        }
    }
}
