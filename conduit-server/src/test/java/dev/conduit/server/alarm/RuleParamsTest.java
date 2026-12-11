package dev.conduit.server.alarm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.alarm.RuleParams.Comparator;
import dev.conduit.server.alarm.RuleParams.DailyParams;
import dev.conduit.server.alarm.RuleParams.Direction;
import dev.conduit.server.alarm.RuleParams.Method;
import dev.conduit.server.alarm.RuleParams.OfflineParams;
import dev.conduit.server.alarm.RuleParams.ThresholdParams;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 规则参数的解析与校验（spec 3.2～3.4）：比较符与属性类型的约束、持续时间范围、离线分钟数、未知字段。 */
class RuleParamsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode node(String json) throws Exception {
        return JSON.readTree(json);
    }

    private static void assertCode(Runnable r, String code) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(code));
    }

    @Test
    void boolPropertyOnlyAllowsEqNe() throws Exception {
        assertCode(() -> parse(RuleType.THRESHOLD,
                "{\"property\":\"on\",\"op\":\"GT\",\"value\":true,\"durationMinutes\":0}", DataType.BOOL),
                "INVALID_RULE_PARAMS");
        RuleParams ok = RuleParams.parse(RuleType.THRESHOLD,
                node("{\"property\":\"on\",\"op\":\"EQ\",\"value\":true,\"durationMinutes\":0}"), DataType.BOOL);
        assertThat(ok).isInstanceOf(ThresholdParams.class);
        assertThat(((ThresholdParams) ok).op()).isEqualTo(Comparator.EQ);
        assertThat(((ThresholdParams) ok).recoverMinutes()).isZero();
    }

    @Test
    void durationOutOfRangeRejected() {
        assertCode(() -> parse(RuleType.THRESHOLD,
                "{\"property\":\"t\",\"op\":\"GT\",\"value\":90,\"durationMinutes\":1441}", DataType.DOUBLE),
                "INVALID_RULE_PARAMS");
        assertCode(() -> parse(RuleType.THRESHOLD,
                "{\"property\":\"t\",\"op\":\"GT\",\"value\":90,\"durationMinutes\":1,\"recoverMinutes\":-1}",
                DataType.DOUBLE), "INVALID_RULE_PARAMS");
    }

    @Test
    void offlineZeroRejected() throws Exception {
        assertCode(() -> parse(RuleType.OFFLINE, "{\"offlineMinutes\":0}", null), "INVALID_RULE_PARAMS");
        assertCode(() -> parse(RuleType.OFFLINE, "{\"offlineMinutes\":1441}", null), "INVALID_RULE_PARAMS");
        assertThat(RuleParams.parse(RuleType.OFFLINE, node("{\"offlineMinutes\":30}"), null))
                .isEqualTo(new OfflineParams(30));
    }

    @Test
    void dailyParamsParseAndRoundTrip() throws Exception {
        RuleParams p = RuleParams.parse(RuleType.DAILY,
                node("{\"property\":\"eday\",\"method\":\"DEVICE_TOTAL\",\"direction\":\"BELOW\",\"limit\":12.5}"),
                DataType.DOUBLE);
        assertThat(p).isEqualTo(new DailyParams("eday", Method.DEVICE_TOTAL, Direction.BELOW, 12.5));
        assertThat(RuleParams.parse(RuleType.DAILY, p.toJson(JSON), DataType.DOUBLE)).isEqualTo(p);
    }

    @Test
    void unknownFieldAndMissingFieldRejected() {
        assertCode(() -> parse(RuleType.OFFLINE, "{\"offlineMinutes\":5,\"extra\":1}", null), "UNKNOWN_FIELD");
        assertCode(() -> parse(RuleType.OFFLINE, "{}", null), "INVALID_RULE_PARAMS");
        assertCode(() -> parse(RuleType.DAILY,
                "{\"property\":\"e\",\"method\":\"SUM\",\"direction\":\"UP\",\"limit\":1}", DataType.DOUBLE),
                "INVALID_RULE_PARAMS");
    }

    @Test
    void thresholdValueMustMatchPropertyType() {
        assertCode(() -> parse(RuleType.THRESHOLD,
                "{\"property\":\"on\",\"op\":\"EQ\",\"value\":1,\"durationMinutes\":0}", DataType.BOOL),
                "INVALID_RULE_PARAMS");
        assertCode(() -> parse(RuleType.THRESHOLD,
                "{\"property\":\"m\",\"op\":\"EQ\",\"value\":1.5,\"durationMinutes\":0}", DataType.ENUM),
                "INVALID_RULE_PARAMS");
        assertCode(() -> parse(RuleType.THRESHOLD,
                "{\"property\":\"t\",\"op\":\"GT\",\"value\":\"hot\",\"durationMinutes\":0}", DataType.DOUBLE),
                "INVALID_RULE_PARAMS");
    }

    private static RuleParams parse(RuleType type, String json, DataType dataType) {
        try {
            return RuleParams.parse(type, node(json), dataType);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
