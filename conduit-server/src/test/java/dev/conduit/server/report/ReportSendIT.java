package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.notification.ReportMailChannel;
import dev.conduit.server.notification.SmtpReportChannel;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import dev.conduit.server.report.ReportTestSupport.MutableClock;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayOutputStream;
import java.io.Writer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.conduit.server.report.ReportTestSupport.finished;
import static dev.conduit.server.report.ReportTestSupport.instant;
import static dev.conduit.server.report.ReportTestSupport.runUntil;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 报表发送（V0.6-C spec 5.4、5.5、7、10，shadow 授权模式）：假通道 + 可前进的时钟，手动驱动生成与发送。
 * 成功发送与附件、无收件人、大文件不带附件、超限通知、重试退避与失败、没有通道、过期不补发、失去租约、半租约释放，
 * 以及经 Mailpit 的真实 SMTP（中文附件文件名与 BOM）。
 * <p>共享测试库里可能有其他测试留下的 READY 运行：每个测试开始前先用假通道把它们发掉，断言一律按本测试的运行 id。
 */
@ExtendWith(OutputCaptureExtension.class)
class ReportSendIT extends IntegrationTestBase {

    private static final Instant START = Instant.parse("2026-12-14T16:00:00Z");
    private static final String LABEL = "2026-12-15";

    @Autowired
    ReportGenerationWorker generation;
    @Autowired
    ReportSendWorker sender;
    @Autowired
    ReportProperties props;
    @Autowired
    ObjectMapper json;
    @Autowired
    Clock systemClock;
    @Autowired
    ReportRunMapper runMapper;

    /** 记录调用的假通道；{@code failures} 次之内抛 SMTP 异常。 */
    static final class FakeChannel implements ReportMailChannel {
        record Sent(List<String> to, String subject, String body, String attachmentName, byte[] attachment) {
        }

        final List<Sent> sent = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger failures = new AtomicInteger();

        @Override
        public void send(List<String> to, String subject, String body, String attachmentName, byte[] attachment) {
            if (failures.getAndDecrement() > 0) {
                throw new MailSendException("smtp down for victim@example.com");
            }
            sent.add(new Sent(List.copyOf(to), subject, body, attachmentName, attachment));
        }

        List<Sent> about(String marker) {
            synchronized (sent) {
                return sent.stream().filter(s -> s.subject().contains(marker)).toList();
            }
        }
    }

    private MutableClock clock;
    private FakeChannel channel;
    private long tenant;
    private String owner;
    private long ownerId;
    private String token;

    @BeforeEach
    void setUp() throws Exception {
        clock = new MutableClock();
        generation.clock = clock;
        sender.clock = clock;
        channel = new FakeChannel();
        sender.channel = channel;
        // 其他测试留下的 READY 运行先发掉（假通道），之后每轮只剩本测试的运行
        for (int i = 0; i < 50 && sender.runOnce() > 0; i++) {
            // drain
        }
        channel.sent.clear();
        sender.lastWarn = null;
        tenant = createTenant("rs-");
        owner = createUser(tenant, Roles.TENANT_ADMIN, false);
        ownerId = userId(owner);
        jdbc.update("update app_user set email = ? where id = ?", owner + "@example.com", ownerId);
        token = bearer(login(owner, TEST_PASSWORD));
    }

    @AfterEach
    void restore() {
        generation.clock = systemClock;
        sender.clock = systemClock;
        sender.channel = sender.configuredChannel();
        sender.afterSend = null;
        sender.maxAttachmentBytes = props.maxAttachmentBytes().toBytes();
    }

    private long schedule(String name, boolean ownerRecipient, String extraSql) {
        long s = ReportTestSupport.schedule(jdbc, tenant, name, ReportType.ALARM_SUMMARY, "{}", null, null, ownerId,
                false);
        if (ownerRecipient) {
            jdbc.update("insert into report_schedule_recipient (tenant_id, schedule_id, user_id) values (?, ?, ?)",
                    tenant, s, ownerId);
        }
        if (extraSql != null) {
            jdbc.update("update report_schedule set extra_emails = " + extraSql + " where id = ?", s);
        }
        return s;
    }

    private ReportDefinition def(String name) {
        return new ReportDefinition(name, ReportType.ALARM_SUMMARY, json.createObjectNode(), ScopeSnapshot.tenant(),
                "Asia/Shanghai", ReportFrequency.DAILY);
    }

    /** 插入一条 PENDING 运行并经生成线程生成到 READY。 */
    private long generated(long schedule, String name) {
        long r = ReportTestSupport.run(jdbc, json, tenant, schedule, def(name), START, START.plus(Duration.ofDays(1)),
                LABEL, Instant.parse("2000-01-01T00:00:00Z"), 0);
        Map<String, Object> row = runUntil(generation, jdbc, r, finished());
        assertThat(row.get("state")).isEqualTo("READY");
        return r;
    }

    /**
     * 直接插入一条 READY 运行。
     *
     * @param csv       未压缩内容（不含 BOM，写入时加）；null 表示没有内容
     * @param reason    原因（TOO_LARGE 等）
     * @param createdAt 创建时刻
     */
    private long ready(long schedule, String name, String label, String csv, String reason, String summary,
                       Instant createdAt) throws Exception {
        byte[] gz = null;
        Long size = null;
        if (csv != null) {
            ReportContent c = new ReportContent(Long.MAX_VALUE);
            Writer w = c.writer();
            w.write('\uFEFF');
            w.write(csv);
            gz = c.gzipped();
            size = c.uncompressedBytes();
        }
        return jdbc.queryForObject("""
                insert into report_run (tenant_id, schedule_id, trigger, period_start, period_end, period_label,
                    definition, state, reason, attempts, next_attempt_at, content, size_bytes, row_count, summary,
                    generated_at, created_at)
                values (?, ?, 'MANUAL', ?, ?, ?, cast(? as jsonb), 'READY', ?, 0, ?, ?, ?, ?, ?, ?, ?) returning id
                """, Long.class, tenant, schedule, Timestamp.from(START), Timestamp.from(START.plus(Duration.ofDays(1))),
                label, def(name).toJson(json).toString(), reason, Timestamp.from(clock.instant().minusSeconds(1)), gz,
                size, csv == null ? null : 1, summary, Timestamp.from(createdAt), Timestamp.from(createdAt));
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("select state, reason, attempts, next_attempt_at, last_error, recipient_count, sent_at, "
                + "content is null as no_content from report_run where id = ?", id);
    }

    /** 反复执行发送轮直到该运行离开 READY 或到达轮数上限。 */
    private Map<String, Object> send(long id) {
        Map<String, Object> r = row(id);
        for (int i = 0; i < 20 && "READY".equals(r.get("state")); i++) {
            sender.runOnce();
            r = row(id);
        }
        return r;
    }

    private byte[] inflated(long id) throws Exception {
        byte[] gz = jdbc.queryForObject("select content from report_run where id = ?", byte[].class, id);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ReportContent.inflateTo(gz, out);
        return out.toByteArray();
    }

    @Test
    void generatedThenSent() throws Exception {
        String name = unique("日报");
        long s = schedule(name, true, "array['extra@example.com', '" + owner.toUpperCase() + "@EXAMPLE.COM']");
        long r = generated(s, name);

        Map<String, Object> row = send(r);

        assertThat(row.get("state")).isEqualTo("SENT");
        assertThat(row.get("reason")).isNull();
        assertThat(row.get("recipient_count")).isEqualTo(2);
        assertThat(instant(row.get("sent_at"))).isEqualTo(clock.instant());
        List<FakeChannel.Sent> mails = channel.about(name);
        assertThat(mails).hasSize(1);
        assertThat(mails.get(0).to()).containsExactly(owner + "@example.com", "extra@example.com");
        assertThat(mails.get(0).subject()).isEqualTo("[报表] " + name + " · " + LABEL);
        assertThat(mails.get(0).attachmentName()).isEqualTo(ReportFiles.fileName(name, LABEL));
        assertThat(mails.get(0).attachment()).isEqualTo(inflated(r));
        assertThat(mails.get(0).body()).contains("见附件").contains("/reports/" + s);
    }

    @Test
    void noRecipientsSentAndDownloadable() throws Exception {
        String name = unique("日报");
        long s = schedule(name, false, null);
        long r = generated(s, name);

        Map<String, Object> row = send(r);

        assertThat(row.get("state")).isEqualTo("SENT");
        assertThat(row.get("reason")).isEqualTo("NO_RECIPIENTS");
        assertThat(row.get("recipient_count")).isEqualTo(0);
        assertThat(row.get("no_content")).isEqualTo(false);
        assertThat(channel.about(name)).isEmpty();
        mvc.perform(get("/api/v1/report-runs/{id}/file", r).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk());
    }

    @Test
    void bigFileWithoutAttachment() throws Exception {
        sender.maxAttachmentBytes = 1024;
        String name = unique("日报");
        long s = schedule(name, true, null);
        long r = ready(s, name, LABEL, "x".repeat(3000), null, "摘要", clock.instant());

        Map<String, Object> row = send(r);

        assertThat(row.get("state")).isEqualTo("SENT");
        List<FakeChannel.Sent> mails = channel.about(name);
        assertThat(mails).hasSize(1);
        assertThat(mails.get(0).attachment()).isNull();
        assertThat(mails.get(0).attachmentName()).isNull();
        assertThat(mails.get(0).body()).contains("文件较大（").contains("请登录平台下载")
                .contains("http://localhost:8090/reports/" + s);
    }

    @Test
    void tooLargeNoticeThenFailed() throws Exception {
        String name = unique("日报");
        long s = schedule(name, true, null);
        String summary = "报表超过上限（60000 行，上限 50000 行），未生成文件，请缩小范围或改用筛选后导出";
        long r = ready(s, name, LABEL, null, "TOO_LARGE", summary, clock.instant());

        Map<String, Object> row = send(r);

        assertThat(row.get("state")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("TOO_LARGE");
        assertThat(row.get("recipient_count")).isEqualTo(1);
        List<FakeChannel.Sent> mails = channel.about(name);
        assertThat(mails).hasSize(1);
        assertThat(mails.get(0).attachment()).isNull();
        assertThat(mails.get(0).body()).contains("报表超过上限（60000 行");

        String quiet = unique("日报");
        long s2 = schedule(quiet, false, null);
        long r2 = ready(s2, quiet, LABEL, null, "TOO_LARGE", summary, clock.instant());
        Map<String, Object> row2 = send(r2);
        assertThat(row2.get("state")).isEqualTo("FAILED");
        assertThat(row2.get("reason")).isEqualTo("TOO_LARGE");
        assertThat(row2.get("recipient_count")).isEqualTo(0);
        assertThat(channel.about(quiet)).isEmpty();
    }

    @Test
    void sendRetriesThenFailed() throws Exception {
        String name = unique("日报");
        long s = schedule(name, true, null);
        long r = ready(s, name, LABEL, "a,b\r\n", null, "摘要", clock.instant());
        channel.failures.set(Integer.MAX_VALUE);

        long[] backoffMinutes = {1, 2, 4, 8};
        for (int attempt = 1; attempt <= 4; attempt++) {
            sender.runOnce();
            Map<String, Object> row = row(r);
            assertThat(row.get("state")).isEqualTo("READY");
            assertThat(row.get("attempts")).isEqualTo(attempt);
            assertThat(instant(row.get("next_attempt_at")))
                    .isEqualTo(clock.instant().plus(Duration.ofMinutes(backoffMinutes[attempt - 1])));
            assertThat((String) row.get("last_error")).contains("MailSendException").doesNotContain("victim@");
            sender.runOnce();   // 未到期：不认领
            assertThat(row(r).get("attempts")).isEqualTo(attempt);
            clock.advance(Duration.ofMinutes(backoffMinutes[attempt - 1]));
        }
        sender.runOnce();
        Map<String, Object> row = row(r);
        assertThat(row.get("state")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("SEND_ERROR");
        assertThat(row.get("attempts")).isEqualTo(5);
        assertThat(channel.about(name)).isEmpty();
        // 发送重试耗尽的运行内容仍在：可下载（最终审查修复 Important 3）
        assertThat(row.get("no_content")).isEqualTo(false);
        mvc.perform(get("/api/v1/report-runs/{id}/file", r).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/report-schedules/{id}/runs", s).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(r))
                .andExpect(jsonPath("$.items[0].canDownload").value(true));
    }

    /** 发送阶段定义快照读不出来（直接改库）：与生成路径一致，直接 FAILED(GENERATION_ERROR)、不重试、不发信（最终审查修复）。 */
    @Test
    void corruptDefinitionOnSendFailsImmediately() throws Exception {
        String name = unique("日报");
        long s = schedule(name, true, null);
        long r = ready(s, name, LABEL, "a,b\r\n", null, "摘要", clock.instant());
        jdbc.update("update report_run set definition = definition - 'type' where id = ?", r);

        Map<String, Object> row = send(r);

        assertThat(row.get("state")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("GENERATION_ERROR");
        assertThat(row.get("attempts")).isEqualTo(0);
        assertThat((String) row.get("last_error")).contains("CorruptSnapshotException");
        assertThat(channel.about(name)).isEmpty();
    }

    @Test
    void noChannelStaysReady() throws Exception {
        sender.channel = null;
        String name = unique("日报");
        long s = schedule(name, true, null);
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            String body = mvc.perform(post("/api/v1/report-schedules/{id}/run", s).header(HttpHeaders.AUTHORIZATION, token))
                    .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
            long r = ((Number) JsonPath.read(body, "$.id")).longValue();
            ids.add(r);
            runUntil(generation, jdbc, r, finished());
            assertThat(sender.runOnce()).isZero();
            assertThat(row(r).get("state")).isEqualTo("READY");
        }
        for (long r : ids) {
            assertThat(row(r).get("state")).isEqualTo("READY");
        }
        mvc.perform(get("/api/v1/report-schedules/{id}/runs", s).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.channelConfigured").value(false));
    }

    @Test
    void expiredAfterChannelConfigured() throws Exception {
        String name = unique("日报");
        long s = schedule(name, true, null);
        Instant old = clock.instant().minus(Duration.ofHours(49));
        long withContent = ready(s, name, LABEL, "a,b\r\n", null, "摘要", old);
        long tooLarge = ready(s, name, "2026-12-14", null, "TOO_LARGE", "报表超过上限", old);

        Map<String, Object> a = send(withContent);
        Map<String, Object> b = send(tooLarge);

        assertThat(a.get("state")).isEqualTo("SKIPPED");
        assertThat(a.get("reason")).isEqualTo("MAIL_EXPIRED");
        assertThat(a.get("no_content")).isEqualTo(false);
        assertThat(b.get("state")).isEqualTo("FAILED");
        assertThat(b.get("reason")).isEqualTo("TOO_LARGE");
        assertThat(channel.about(name)).isEmpty();
        mvc.perform(get("/api/v1/report-runs/{id}/file", withContent).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk());
    }

    @Test
    void sendLeaseLost(CapturedOutput output) throws Exception {
        String name = unique("日报");
        long s = schedule(name, true, null);
        long r = ready(s, name, LABEL, "a,b\r\n", null, "摘要", clock.instant());
        sender.afterSend = claim -> {
            if (claim.id() == r) {
                jdbc.update("update report_run set next_attempt_at = next_attempt_at + interval '1 second' where id = ?",
                        r);
            }
        };

        sender.runOnce();

        Map<String, Object> row = row(r);
        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("sent_at")).isNull();
        assertThat(row.get("recipient_count")).isNull();
        assertThat(channel.about(name)).hasSize(1);   // 已发出（至少一次），结果未写入
        assertThat(output.getOut()).contains("Report run " + r + " lost its lease during sending");
    }

    @Test
    void sendReleaseAfterHalfLease() throws Exception {
        String name = unique("日报");
        long s = schedule(name, true, null);
        long first = ready(s, name, LABEL, "a,b\r\n", null, "摘要", clock.instant());
        long second = ready(s, name, "2026-12-14", "a,b\r\n", null, "摘要", clock.instant());
        AtomicBoolean advanced = new AtomicBoolean();
        sender.afterSend = claim -> {
            if (advanced.compareAndSet(false, true)) {
                clock.advance(Duration.ofMinutes(3));
            }
        };

        sender.runOnce();

        assertThat(row(first).get("state")).isEqualTo("SENT");
        Map<String, Object> released = row(second);
        assertThat(released.get("state")).isEqualTo("READY");
        assertThat(released.get("attempts")).isEqualTo(0);
        assertThat(instant(released.get("next_attempt_at"))).isEqualTo(clock.instant());
        assertThat(channel.about(name)).hasSize(1);
        sender.afterSend = null;
        assertThat(send(second).get("state")).isEqualTo("SENT");
    }

    /**
     * 写回带源状态条件：终态的 next_attempt_at 仍等于令牌，提交确认丢失后用同一令牌重试（退避、结束、发送结果、释放）
     * 都不能把终态改回去。
     */
    @Test
    void writeBackRequiresSourceState() throws Exception {
        String name = unique("日报");
        long s = schedule(name, true, null);
        long r = ready(s, name, LABEL, "a,b\r\n", null, "摘要", clock.instant());
        Instant token = clock.instant().plus(Duration.ofMinutes(5)).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        jdbc.update("update report_run set state = 'SENT', next_attempt_at = ? where id = ?", Timestamp.from(token), r);
        Instant now = clock.instant();

        int changed = dev.conduit.server.tenant.TenantContext.callAs(tenant, () ->
                runMapper.retry(r, token, RunState.READY, 1, now, "x", RunState.READY)
                        + runMapper.finish(r, token, RunState.READY, RunState.FAILED, RunReason.SEND_ERROR, "x", 5)
                        + runMapper.completeSend(r, token, RunState.SENT, null, 3, now)
                        + runMapper.release(r, token, RunState.READY, now)
                        + runMapper.retry(r, token, RunState.GENERATING, 1, now, "x", RunState.PENDING)
                        + runMapper.completeGeneration(r, token, new byte[0], 0, 0, "", "en", now)
                        + runMapper.markTooLarge(r, token, "", "en", now));

        assertThat(changed).isZero();
        assertThat(row(r)).containsEntry("state", "SENT").containsEntry("attempts", 0);
    }

    @Test
    void smtpReportChannelViaMailpit() throws Exception {
        try (GenericContainer<?> mailpit = new GenericContainer<>(DockerImageName.parse("axllent/mailpit:v1.27.4"))
                .withExposedPorts(1025, 8025)) {
            mailpit.start();
            JavaMailSenderImpl mail = new JavaMailSenderImpl();
            mail.setHost(mailpit.getHost());
            mail.setPort(mailpit.getMappedPort(1025));
            sender.channel = new SmtpReportChannel(mail, "report@conduit.test");
            String address = unique("rcpt") + "@example.com";
            jdbc.update("update app_user set email = ? where id = ?", address, ownerId);
            long s = schedule("光伏逆变器周报", true, null);
            long r = ready(s, "光伏逆变器周报", "2026-12-07~2026-12-13", "时间,设备\r\n", null, "摘要",
                    clock.instant());

            assertThat(send(r).get("state")).isEqualTo("SENT");

            String api = "http://" + mailpit.getHost() + ":" + mailpit.getMappedPort(8025) + "/api/v1/";
            HttpClient http = HttpClient.newHttpClient();
            JsonNode messages = json.readTree(http.send(HttpRequest.newBuilder(URI.create(api + "messages")).build(),
                    HttpResponse.BodyHandlers.ofString()).body()).path("messages");
            String id = null;
            for (JsonNode m : messages) {
                for (JsonNode to : m.path("To")) {
                    if (address.equals(to.path("Address").asText())) {
                        id = m.path("ID").asText();
                        assertThat(m.path("Subject").asText()).isEqualTo("[报表] 光伏逆变器周报 · 2026-12-07~2026-12-13");
                    }
                }
            }
            assertThat(id).isNotNull();
            JsonNode detail = json.readTree(http.send(HttpRequest.newBuilder(URI.create(api + "message/" + id)).build(),
                    HttpResponse.BodyHandlers.ofString()).body());
            JsonNode att = detail.path("Attachments").get(0);
            assertThat(att.path("FileName").asText()).isEqualTo("光伏逆变器周报-2026-12-07~2026-12-13.csv");
            assertThat(att.path("ContentType").asText()).startsWith("text/csv");
            byte[] bytes = http.send(HttpRequest.newBuilder(URI.create(api + "message/" + id + "/part/"
                    + att.path("PartID").asText())).build(), HttpResponse.BodyHandlers.ofByteArray()).body();
            assertThat(bytes).startsWith((byte) 0xEF, (byte) 0xBB, (byte) 0xBF);
            assertThat(new String(bytes, StandardCharsets.UTF_8)).isEqualTo("\uFEFF时间,设备\r\n");
            assertThat(detail.path("Text").asText()).contains("光伏逆变器周报");
        }
    }

    /** 报表语言跟随负责人（国际化 B）：附件、摘要、邮件与运行上记的语言一致。 */
    @Test
    void englishOwnerGetsEnglishReportAndMail() throws Exception {
        jdbc.update("update app_user set locale = 'en' where username = ?", owner);
        String name = unique("daily");
        long s = schedule(name, true, "array['extra@example.com']");
        long r = generated(s, name);
        // 生成之后负责人改语言，已生成的运行仍按生成时的语言发送
        jdbc.update("update app_user set locale = 'zh-CN' where username = ?", owner);

        send(r);

        assertThat(jdbc.queryForObject("select locale from report_run where id = ?", String.class, r)).isEqualTo("en");
        assertThat(new String(inflated(r), java.nio.charset.StandardCharsets.UTF_8)).startsWith("\uFEFFAlarm ID,Severity,");
        FakeChannel.Sent mail = channel.about(name).getFirst();
        assertThat(mail.subject()).isEqualTo("[Report] " + name + " · " + LABEL);
        assertThat(mail.body()).contains("Type: Alarm summary", "By severity: critical", "The report file is attached.")
                .doesNotContain("级别");
    }
}
