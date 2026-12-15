package dev.conduit.server.alarm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.IntNode;
import dev.conduit.server.alarm.RuleParams.Comparator;
import dev.conduit.server.alarm.RuleParams.DailyParams;
import dev.conduit.server.alarm.RuleParams.Direction;
import dev.conduit.server.alarm.RuleParams.Method;
import dev.conduit.server.alarm.RuleParams.OfflineParams;
import dev.conduit.server.alarm.RuleParams.ThresholdParams;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 规则的判定指纹（V0.5-B spec 6.1）：只由判定参数决定；名称、级别、附加邮箱、范围、版本不同指纹相同，
 * 任一判定参数不同则指纹不同；指纹从不为 0（0 留给「未知」）。
 */
class AlarmRuleFingerprintTest {

    private static AlarmRule rule(String name, Severity severity, List<String> emails, long version, RuleType type,
                                  RuleParams params) {
        return new AlarmRule(7, 1, 100, "pk", null, null, name, type, severity, true, params, emails, version);
    }

    private static AlarmRule threshold(String property, Comparator op, JsonNode value, int n, int m) {
        return rule("油温过高", Severity.CRITICAL, List.of(), 1, RuleType.THRESHOLD,
                new ThresholdParams(property, op, value, n, m));
    }

    @Test
    void nonJudgmentFieldsDoNotChangeFingerprint() {
        AlarmRule a = threshold("oilTemp", Comparator.GT, IntNode.valueOf(90), 3, 0);
        AlarmRule b = new AlarmRule(7, 1, 100, "pk", 5L, 6L, "绕组温度过高", RuleType.THRESHOLD, Severity.MINOR, true,
                new ThresholdParams("oilTemp", Comparator.GT, IntNode.valueOf(90), 3, 0), List.of("a@example.test"),
                9);
        assertThat(a.judgmentFingerprint()).isEqualTo(b.judgmentFingerprint()).isNotZero();
    }

    @Test
    void eachJudgmentParamChangesFingerprint() {
        long base = threshold("oilTemp", Comparator.GT, IntNode.valueOf(90), 3, 0).judgmentFingerprint();
        assertThat(List.of(
                threshold("windTemp", Comparator.GT, IntNode.valueOf(90), 3, 0),
                threshold("oilTemp", Comparator.GE, IntNode.valueOf(90), 3, 0),
                threshold("oilTemp", Comparator.GT, IntNode.valueOf(91), 3, 0),
                threshold("oilTemp", Comparator.GT, BooleanNode.TRUE, 3, 0),
                threshold("oilTemp", Comparator.GT, IntNode.valueOf(90), 4, 0),
                threshold("oilTemp", Comparator.GT, IntNode.valueOf(90), 3, 1)))
                .extracting(AlarmRule::judgmentFingerprint).doesNotContain(base);

        long off5 = rule("离线", Severity.MAJOR, List.of(), 1, RuleType.OFFLINE, new OfflineParams(5))
                .judgmentFingerprint();
        long off6 = rule("离线", Severity.MAJOR, List.of(), 1, RuleType.OFFLINE, new OfflineParams(6))
                .judgmentFingerprint();
        assertThat(off5).isNotEqualTo(off6);

        DailyParams d = new DailyParams("eday", Method.SUM, Direction.BELOW, 50);
        long day = rule("日", Severity.MAJOR, List.of(), 1, RuleType.DAILY, d).judgmentFingerprint();
        assertThat(List.of(new DailyParams("etotal", Method.SUM, Direction.BELOW, 50),
                new DailyParams("eday", Method.DEVICE_TOTAL, Direction.BELOW, 50),
                new DailyParams("eday", Method.SUM, Direction.ABOVE, 50),
                new DailyParams("eday", Method.SUM, Direction.BELOW, 50.5)))
                .extracting(p -> rule("日", Severity.MAJOR, List.of(), 1, RuleType.DAILY, p).judgmentFingerprint())
                .doesNotContain(day);
    }
}
