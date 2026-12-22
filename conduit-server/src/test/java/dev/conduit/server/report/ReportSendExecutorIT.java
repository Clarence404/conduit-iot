package dev.conduit.server.report;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.notification.ReportMailChannel;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.test.annotation.DirtiesContext;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 「立即运行」唤醒执行线程（V0.6-C spec 5.3）：执行器打开、注入一个假通道 Bean，{@code runNow} 之后不等轮询间隔
 * （本上下文把 run-poll 调到 1 分钟），10 秒内生成并发出。{@code channelConfigured} 由通道 Bean 是否存在决定。
 * <p>{@code @DirtiesContext}：本类的上下文带着运行中的执行器，测试结束即关闭，不被其他测试类复用。
 * 这是 brief 中 {@code ReportSendIT.runNowWakesExecutor}，因需要单独的上下文另成一类。
 */
@SpringBootTest(properties = {"conduit.report.executor.enabled=true", "conduit.report.run-poll=1m",
        "conduit.report.schedule-poll=1h"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ReportSendExecutorIT extends IntegrationTestBase {

    /** 只记录主题的假通道。 */
    static final class RecordingChannel implements ReportMailChannel {
        final List<String> subjects = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public void send(List<String> to, String subject, String body, String attachmentName, byte[] attachment) {
            subjects.add(subject);
        }
    }

    @TestConfiguration
    static class ChannelConfig {
        @Bean
        RecordingChannel recordingChannel() {
            return new RecordingChannel();
        }
    }

    @Autowired
    RecordingChannel channel;
    @Autowired
    ReportScheduler scheduler;

    /**
     * 共享测试库里其他测试留下的到期运行先由执行线程处理掉（最多 60 秒），避免占满本测试那一轮的认领名额；
     * 排不空即失败（否则后面的 10 秒断言失败原因不明）。入队间隔调到 1 小时，测试期间调度器不再入队新运行。
     */
    private void drainLeftovers() throws InterruptedException {
        int due = -1;
        for (int i = 0; i < 300; i++) {
            due = jdbc.queryForObject("select count(*) from report_run where state in ('PENDING', 'GENERATING', "
                    + "'READY') and next_attempt_at <= now()", Integer.class);
            if (due == 0) {
                break;
            }
            scheduler.wake();
            Thread.sleep(200);
        }
        assertThat(due).as("leftover due report runs not drained within 60s").isZero();
    }

    @Test
    void runNowWakesExecutor() throws Exception {
        long tenant = createTenant("rsx-");
        String owner = createUser(tenant, Roles.TENANT_ADMIN, false);
        long ownerId = userId(owner);
        jdbc.update("update app_user set email = ? where id = ?", owner + "@example.com", ownerId);
        String name = unique("日报");
        long s = ReportTestSupport.schedule(jdbc, tenant, name, ReportType.ALARM_SUMMARY, "{}", null, null, ownerId,
                false);
        jdbc.update("insert into report_schedule_recipient (tenant_id, schedule_id, user_id) values (?, ?, ?)", tenant,
                s, ownerId);
        String token = bearer(login(owner, TEST_PASSWORD));
        drainLeftovers();
        // 让执行线程睡进 1 分钟的等待
        Thread.sleep(1000);

        long started = System.nanoTime();
        String body = mvc.perform(post("/api/v1/report-schedules/{id}/run", s).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        long r = ((Number) JsonPath.read(body, "$.id")).longValue();

        Map<String, Object> row = null;
        while (System.nanoTime() - started < 10_000_000_000L) {
            row = jdbc.queryForMap("select state, recipient_count from report_run where id = ?", r);
            if ("SENT".equals(row.get("state"))) {
                break;
            }
            Thread.sleep(200);
        }
        assertThat(row).containsEntry("state", "SENT").containsEntry("recipient_count", 1);
        assertThat(channel.subjects).anyMatch(sub -> sub.contains(name));
        mvc.perform(get("/api/v1/report-schedules/{id}/runs", s).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.channelConfigured").value(true));
    }
}
