package dev.conduit.server.report;

import dev.conduit.server.web.TestErrorMessages;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import dev.conduit.server.report.ReportMailContent.Attachment;
import dev.conduit.server.report.ReportMailContent.Mail;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link ReportMailContent}：主题单行化、正文周期 / 快照说明 / 附件说明 / 详情链接（V0.6-C spec 10、5.4、5.5）。 */
class ReportMailContentTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String URL = "http://localhost:8090";

    private static ReportDefinition def(String name, ReportType type, ScopeSnapshot scope, ReportFrequency f) {
        return new ReportDefinition(name, type, JSON.createObjectNode(), scope, "Asia/Shanghai", f);
    }

    private static ReportRun run(String start, String end, String label) {
        ReportRun r = new ReportRun();
        r.setId(77L);
        r.setPeriodStart(OffsetDateTime.parse(start));
        r.setPeriodEnd(OffsetDateTime.parse(end));
        r.setPeriodLabel(label);
        r.setGeneratedAt(OffsetDateTime.parse("2026-12-16T00:00:03Z"));
        r.setRowCount(12);
        r.setSizeBytes(4096);
        r.setSummary("按级别：紧急 1 条");
        r.setNextAttemptAt(OffsetDateTime.parse("2031-01-01T00:00:00Z"));
        return r;
    }

    private static ReportRun daily() {
        return run("2026-12-14T16:00:00Z", "2026-12-15T16:00:00Z", "2026-12-15");
    }

    @Test
    void subjectIsOneLine() {
        Mail weekly = ReportMailContent.compose(def("光伏逆变器周报", ReportType.TELEMETRY, ScopeSnapshot.tenant(),
                ReportFrequency.WEEKLY), run("2026-12-06T16:00:00Z", "2026-12-13T16:00:00Z", "2026-12-07~2026-12-13"),
                5, Attachment.ATTACHED, URL, TestErrorMessages.zh());
        assertThat(weekly.subject()).isEqualTo("[报表] 光伏逆变器周报 · 2026-12-07~2026-12-13");

        Mail evil = ReportMailContent.compose(def("日报\r\nBcc: x@y.z\u2028尾", ReportType.ALARM_SUMMARY,
                ScopeSnapshot.tenant(), ReportFrequency.DAILY), daily(), 5, Attachment.ATTACHED, URL, TestErrorMessages.zh());
        assertThat(evil.subject()).isEqualTo("[报表] 日报  Bcc: x@y.z 尾 · 2026-12-15")
                .doesNotContain("\r").doesNotContain("\n").doesNotContain("\u2028");
    }

    @Test
    void bodyHasPeriodScopeAndLink() {
        Mail m = ReportMailContent.compose(def("告警日报", ReportType.ALARM_SUMMARY,
                new ScopeSnapshot(ReportDefinition.SCOPE_SITE, 3L, "s1", "一号站"), ReportFrequency.DAILY), daily(), 5,
                Attachment.ATTACHED, URL, TestErrorMessages.zh());
        assertThat(m.body())
                .contains("告警日报")
                .contains("告警汇总")
                .contains("站点：一号站")
                .contains("2026-12-15 00:00 ～ 2026-12-16 00:00（Asia/Shanghai）")
                .contains("2026-12-16 08:00:03")
                .contains("12")
                .contains("按级别：紧急 1 条")
                .contains("见附件")
                .contains("http://localhost:8090/reports/5")
                .doesNotContain("设备状态为生成时刻的快照")
                .doesNotContain("2031");   // 不含令牌（next_attempt_at）
    }

    @Test
    void deviceStatusMentionsSnapshot() {
        Mail m = ReportMailContent.compose(def("设备日报", ReportType.DEVICE_STATUS, ScopeSnapshot.tenant(),
                ReportFrequency.DAILY), daily(), 5, Attachment.ATTACHED, URL, TestErrorMessages.zh());
        assertThat(m.body()).contains("设备状态为生成时刻的快照").contains("全租户");
    }

    @Test
    void tooBigToAttachPointsToDownload() {
        ReportRun r = daily();
        r.setSizeBytes(12 * 1024 * 1024 + 1000);
        Mail m = ReportMailContent.compose(def("告警日报", ReportType.ALARM_SUMMARY, ScopeSnapshot.tenant(),
                ReportFrequency.DAILY), r, 9, Attachment.TOO_BIG_TO_ATTACH, URL + "/", TestErrorMessages.zh());
        assertThat(m.body()).contains("文件较大（12.0 MiB），请登录平台下载").contains("http://localhost:8090/reports/9")
                .doesNotContain("见附件");
    }

    @Test
    void tooLargeExplainsLimit() {
        ReportRun r = daily();
        r.setRowCount(null);
        r.setSizeBytes(null);
        r.setSummary("报表超过上限（60000 行，上限 50000 行），未生成文件，请缩小范围或改用筛选后导出");
        Mail m = ReportMailContent.compose(def("告警日报", ReportType.ALARM_SUMMARY, ScopeSnapshot.tenant(),
                ReportFrequency.DAILY), r, 9, Attachment.TOO_LARGE, URL, TestErrorMessages.zh());
        assertThat(m.body()).contains("报表超过上限").contains("60000 行").doesNotContain("见附件");

        r.setSummary(null);
        assertThat(ReportMailContent.compose(def("告警日报", ReportType.ALARM_SUMMARY, ScopeSnapshot.tenant(),
                ReportFrequency.DAILY), r, 9, Attachment.TOO_LARGE, URL, TestErrorMessages.zh()).body()).contains("报表超过上限");
    }

    @Test
    void noLinkWithoutPublicUrl() {
        for (String url : new String[]{null, "", "  "}) {
            Mail m = ReportMailContent.compose(def("告警日报", ReportType.ALARM_SUMMARY,
                    new ScopeSnapshot(ReportDefinition.SCOPE_PROJECT, 2L, "p1", "华东项目"), ReportFrequency.DAILY),
                    daily(), 5, Attachment.TOO_BIG_TO_ATTACH, url, TestErrorMessages.zh());
            assertThat(m.body()).doesNotContain("/reports/").contains("项目：华东项目").contains("请登录平台下载");
        }
    }
}
