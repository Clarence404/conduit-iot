package dev.conduit.server.report;

import dev.conduit.server.web.TestErrorMessages;
import dev.conduit.server.alarm.AlarmDtos.AlarmView;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 告警汇总摘要（spec 3.1）：按级别、按当前状态、告警最多的前 10 台设备；摘要截到 8 KiB。 */
class AlarmSummaryGeneratorTest {

    private static long seq;

    private static AlarmView alarm(String severity, String state, String deviceKey, String deviceName) {
        return new AlarmView(++seq, 1L, "规则", "THRESHOLD", severity, "pk", "产品", deviceKey, deviceName, "站点", state,
                "ACTIVE", OffsetDateTime.now(), null, null, null, null, null, null, null, null, null, false, null, null,
                null);
    }

    @Test
    void summaryBySeverityStateAndTopDevices() {
        AlarmSummaryGenerator.Tally tally = new AlarmSummaryGenerator.Tally();
        tally.onRow(alarm("CRITICAL", "ACTIVE", "k01", "一号"));
        tally.onRow(alarm("CRITICAL", "UNACKED", "k01", "一号"));
        tally.onRow(alarm("MAJOR", "CLOSED", "k02", "二号"));

        List<String> lines = List.of(tally.summary(TestErrorMessages.zh()).split("\n"));

        assertThat(lines.get(0)).isEqualTo("按级别：紧急 2 条，重要 1 条，次要 0 条");
        assertThat(lines.get(1)).isEqualTo("按状态：活跃 1 条，待确认 1 条，已关闭 1 条");
        assertThat(lines.get(2)).isEqualTo("告警最多的设备：");
        assertThat(lines.subList(3, lines.size())).containsExactly("一号（k01）2 条", "二号（k02）1 条");
    }

    /** 12 台设备只列 10 台：条数倒序，同数按 Key 升序。 */
    @Test
    void topTenDevicesOrdered() {
        AlarmSummaryGenerator.Tally tally = new AlarmSummaryGenerator.Tally();
        for (int i = 1; i <= 12; i++) {
            String key = String.format("k%02d", i);
            int n = i == 12 ? 5 : (i == 7 ? 3 : 1);
            for (int j = 0; j < n; j++) {
                tally.onRow(alarm("MINOR", "ACTIVE", key, "设备" + i));
            }
        }

        List<String> lines = List.of(tally.summary(TestErrorMessages.zh()).split("\n"));

        assertThat(lines.get(0)).isEqualTo("按级别：紧急 0 条，重要 0 条，次要 18 条");
        assertThat(lines.subList(3, lines.size())).containsExactly(
                "设备12（k12）5 条", "设备7（k07）3 条", "设备1（k01）1 条", "设备2（k02）1 条", "设备3（k03）1 条",
                "设备4（k04）1 条", "设备5（k05）1 条", "设备6（k06）1 条", "设备8（k08）1 条", "设备9（k09）1 条");
    }

    @Test
    void noAlarms() {
        String summary = new AlarmSummaryGenerator.Tally().summary(TestErrorMessages.zh());
        assertThat(summary).isEqualTo("按级别：紧急 0 条，重要 0 条，次要 0 条\n按状态：活跃 0 条，待确认 0 条，已关闭 0 条\n"
                + "告警最多的设备：无");
    }

    /** 摘要写库前截到 8 KiB（UTF-8 字节、按码点边界），末尾加「…」。 */
    @Test
    void summaryTruncatedTo8KiB() {
        String longText = "告".repeat(5000);   // 15,000 字节
        String cut = ReportGenerator.truncateSummary(longText);
        byte[] bytes = cut.getBytes(StandardCharsets.UTF_8);
        assertThat(bytes.length).isLessThanOrEqualTo(8192);
        assertThat(cut).endsWith("…");
        assertThat(cut.substring(0, cut.length() - 1)).matches("告+");
        assertThat(cut.length() - 1).isEqualTo((8192 - 3) / 3);

        // 含代理对的字符不被截断成半个
        String emoji = "😀".repeat(3000);   // 每个 4 字节
        String cutEmoji = ReportGenerator.truncateSummary(emoji);
        assertThat(cutEmoji.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(8192);
        String body = cutEmoji.substring(0, cutEmoji.length() - 1);
        assertThat(body.codePointCount(0, body.length()) * 2).isEqualTo(body.length());

        assertThat(ReportGenerator.truncateSummary("短摘要")).isEqualTo("短摘要");
        assertThat(ReportGenerator.truncateSummary(null)).isNull();
    }
}
