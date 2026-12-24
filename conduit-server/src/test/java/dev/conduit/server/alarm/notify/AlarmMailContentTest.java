package dev.conduit.server.alarm.notify;

import dev.conduit.server.web.Localized;
import dev.conduit.server.web.TestErrorMessages;
import dev.conduit.server.alarm.notify.AlarmMailContent.Facts;
import dev.conduit.server.alarm.notify.AlarmMailContent.Mail;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 告警邮件内容（V0.5-B spec 5.3）：主题含级别与规则名；正文时刻按站点时区；公开地址为空时不带链接；
 * 合并邮件写明开启 / 恢复次数与当前状态；正文不含任何密钥字段。
 */
class AlarmMailContentTest {

    /** 2026-12-11T02:00:00Z = 上海 10:00、伦敦 02:00。 */
    private static final Instant OPENED = Instant.parse("2026-12-11T02:00:00Z");

    private static Facts facts(String status, ZoneId zone) {
        return new Facts(42, "CRITICAL", "绕组温度过高", "1 号变压器", "dk-transformer-1", "变压器温控器", "华东一站", zone,
                status, null, OPENED, "92.3", "绕组温度 92.3 ℃ > 90 ℃ 持续 3 分钟",
                "RECOVERED".equals(status) ? OPENED.plusSeconds(600) : null, "85.0", null);
    }

    @Test
    void subjectHasSeverityAndRuleName() {
        Mail m = AlarmMailContent.opened(facts("ACTIVE", ZoneId.of("Asia/Shanghai")), "https://iot.example.test", TestErrorMessages.zh());
        assertThat(m.subject()).contains("紧急").contains("绕组温度过高").contains("开启").contains("1 号变压器");
        Mail r = AlarmMailContent.recovered(facts("RECOVERED", ZoneId.of("Asia/Shanghai")), "", TestErrorMessages.zh());
        assertThat(r.subject()).contains("紧急").contains("绕组温度过高").contains("恢复");
        assertThat(r.body()).contains("2026-12-11 10:10:00");
    }

    @Test
    void bodyHasDeviceProductSiteMessageAndSiteLocalTime() {
        Mail sh = AlarmMailContent.opened(facts("ACTIVE", ZoneId.of("Asia/Shanghai")), "", TestErrorMessages.zh());
        assertThat(sh.body()).contains("1 号变压器").contains("dk-transformer-1").contains("变压器温控器")
                .contains("华东一站").contains("绕组温度 92.3 ℃ > 90 ℃ 持续 3 分钟")
                .contains("2026-12-11 10:00:00").contains("Asia/Shanghai");
        Mail ldn = AlarmMailContent.opened(facts("ACTIVE", ZoneId.of("Europe/London")), "", TestErrorMessages.zh());
        assertThat(ldn.body()).contains("2026-12-11 02:00:00").contains("Europe/London");
    }

    @Test
    void linkOnlyWhenPublicUrlConfigured() {
        Mail with = AlarmMailContent.opened(facts("ACTIVE", ZoneId.of("Asia/Shanghai")), "https://iot.example.test//", TestErrorMessages.zh());
        assertThat(with.body()).contains("https://iot.example.test/alarms/42");
        Mail without = AlarmMailContent.opened(facts("ACTIVE", ZoneId.of("Asia/Shanghai")), "", TestErrorMessages.zh());
        assertThat(without.body()).doesNotContain("http").doesNotContain("/alarms/");
        Mail nullUrl = AlarmMailContent.opened(facts("ACTIVE", ZoneId.of("Asia/Shanghai")), null, TestErrorMessages.zh());
        assertThat(nullUrl.body()).doesNotContain("http");
    }

    @Test
    void digestHasCountsAndCurrentState() {
        Mail d = AlarmMailContent.digest(facts("ACTIVE", ZoneId.of("Asia/Shanghai")), 3, 3, OPENED, "", TestErrorMessages.zh());
        assertThat(d.subject()).contains("紧急").contains("绕组温度过高").contains("汇总");
        assertThat(d.body()).contains("开启 3 次、恢复 3 次").contains("当前状态：活跃").contains("2026-12-11 10:00:00");
        Mail recovered = AlarmMailContent.digest(facts("RECOVERED", ZoneId.of("Asia/Shanghai")), 1, 2, OPENED, "", TestErrorMessages.zh());
        assertThat(recovered.body()).contains("开启 1 次、恢复 2 次").contains("当前状态：已恢复");
    }

    @Test
    void subjectStripsLineBreaksAndControlCharacters() {
        Facts f = new Facts(42, "CRITICAL", "温度\r\nBcc: x@example.test", "1 号\u0000变压器\u2028\t", "dk", "p", "s",
                ZoneId.of("Asia/Shanghai"), "ACTIVE", null, OPENED, "1", "m", null, null, null);
        for (Mail m : new Mail[]{AlarmMailContent.opened(f, "", TestErrorMessages.zh()), AlarmMailContent.recovered(f, "", TestErrorMessages.zh()),
                AlarmMailContent.digest(f, 1, 0, OPENED, "", TestErrorMessages.zh())}) {
            assertThat(m.subject()).doesNotContain("\r").doesNotContain("\n").doesNotContain("\u0000")
                    .doesNotContain("\u2028").doesNotContain("\t").contains("温度").contains("Bcc: x@example.test")
                    .contains("1 号");
            assertThat(m.subject().codePoints().noneMatch(Character::isISOControl)).isTrue();
        }
    }

    @Test
    void assignedSubjectAndBody() {
        Facts f = new Facts(42, "CRITICAL", "温度\r\nBcc: x@example.test", "1 号\u0000变压器\u2028", "dk-transformer-1",
                "变压器温控器", "华东一站", ZoneId.of("Asia/Shanghai"), "ACTIVE", null, OPENED, "92.3", "绕组温度过高",
                null, null, null);
        Mail m = AlarmMailContent.assigned(f, "张工", "李主管", "请今天到现场", "https://iot.example.test/", TestErrorMessages.zh());
        assertThat(m.subject()).startsWith("[告警指派] ").contains("温度").contains("Bcc: x@example.test")
                .contains(" · 1 号").doesNotContain("\r").doesNotContain("\n").doesNotContain("\u2028");
        assertThat(m.subject().codePoints().noneMatch(Character::isISOControl)).isTrue();
        assertThat(m.body()).contains("被指派人：张工").contains("指派人：李主管").contains("备注：请今天到现场")
                .contains("dk-transformer-1").contains("变压器温控器").contains("华东一站").contains("绕组温度过高")
                .contains("2026-12-11 10:00:00").contains("https://iot.example.test/alarms/42");
        Mail noNote = AlarmMailContent.assigned(facts("ACTIVE", ZoneId.of("Asia/Shanghai")), "张工", "李主管", null, "", TestErrorMessages.zh());
        assertThat(noNote.subject()).isEqualTo("[告警指派] 绕组温度过高 · 1 号变压器");
        assertThat(noNote.body()).doesNotContain("备注").doesNotContain("http");
    }

    @Test
    void noSecretFields() {
        Mail m = AlarmMailContent.opened(facts("ACTIVE", ZoneId.of("Asia/Shanghai")), "https://iot.example.test", TestErrorMessages.zh());
        String all = (m.subject() + m.body()).toLowerCase();
        assertThat(all).doesNotContain("secret").doesNotContain("token").doesNotContain("password")
                .doesNotContain("密钥").doesNotContain("令牌");
        // Facts 只有展示字段：没有任何密钥 / 令牌组件
        assertThat(Facts.class.getRecordComponents()).extracting(c -> c.getName().toLowerCase())
                .noneMatch(n -> n.contains("secret") || n.contains("token") || n.contains("hash"));
    }

    @Test
    void englishMailHasNoChineseSystemText() {
        Facts f = new Facts(7, "CRITICAL", "Daily output", "INV-01", "xb-pv-001", "Inverter", "East site",
                ZoneId.of("Asia/Shanghai"), "RECOVERED", null, OPENED, "50.1", "eday 当日累计 50.1 kWh > 上限 50 kWh",
                OPENED.plusSeconds(60), "无数据", "当日结束，次日重新累计");
        Localized en = TestErrorMessages.en();
        for (Mail m : new Mail[]{AlarmMailContent.opened(f, "https://iot.example.test", en),
                AlarmMailContent.recovered(f, "https://iot.example.test", en),
                AlarmMailContent.digest(f, 2, 1, OPENED, "https://iot.example.test", en),
                AlarmMailContent.digest(f, 2, 1, null, "", en),
                AlarmMailContent.assigned(f, "Zhang", "Li", "on site", "https://iot.example.test", en)}) {
            assertThat(m.subject() + m.body()).doesNotContainPattern("[\\u3000-\\u303f\\u4e00-\\u9fff\\uff00-\\uffef]");
        }
        Mail r = AlarmMailContent.recovered(f, "", en);
        assertThat(r.subject()).isEqualTo("[Critical] Alarm recovered: Daily output - INV-01");
        assertThat(r.body()).contains("Message: eday daily total 50.1 kWh > upper limit 50 kWh\n",
                "Value at recovery: No data\n",
                "Recovery reason: The day ended; the total starts again the next day\n");
    }
}
