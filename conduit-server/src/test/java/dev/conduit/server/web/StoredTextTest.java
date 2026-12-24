package dev.conduit.server.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 库里已存的系统中文按语言显示（国际化 B 第 3 节）。样本即数据库里已经存在的写法，<b>不得修改或删除</b>：改了目录或句式后
 * 旧数据认不出来，这里会失败。
 */
class StoredTextTest {

    private final Localized zh = TestErrorMessages.zh();
    private final Localized en = TestErrorMessages.en();

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "日发电量 当日累计 50.1 kWh > 上限 50 kWh|日发电量 daily total 50.1 kWh > upper limit 50 kWh",
            "用水量 当日累计 3 > 上限 2.5|用水量 daily total 3 > upper limit 2.5",
            "日发电量 当日累计 12.5 kWh < 下限 20 kWh|日发电量 daily total 12.5 kWh < lower limit 20 kWh",
            "日发电量 当日无数据，低于下限 20 kWh|日发电量 has no data for the day, below the lower limit 20 kWh",
            "当日累计 21 kWh 达到下限 20 kWh|Daily total 21 kWh reached the lower limit 20 kWh",
            "当日结束，次日重新累计|The day ended; the total starts again the next day",
            "仍未达标（当日值 12.5 kWh）|Still below the limit (daily total 12.5 kWh)",
            "仍未达标（当日无数据）|Still below the limit (no data for the day)",
            "无数据|No data",
            "绕组温度 92.3 ℃ > 90 ℃ 持续 3 分钟|绕组温度 92.3 ℃ > 90 ℃ for 3 min",
            "绕组温度 65 ℃ 不满足 > 90 ℃|绕组温度 65 ℃ no longer meets > 90 ℃",
            "绕组温度 65 ℃ 不满足 > 90 ℃ 持续 5 分钟|绕组温度 65 ℃ no longer meets > 90 ℃ for 5 min",
            "阀门 true = true 持续 1 分钟|阀门 true = true for 1 min",
            "设备离线超过 1 分钟|Device offline for more than 1 min",
            "设备有数据上报|Device reported data",
            "设备已上线|Device is online",
            "重复开启已忽略|Duplicate opening ignored",
            "手工关闭|Closed manually",
            "规则已删除|Rule deleted",
            "规则已停用|Rule disabled",
            "设备已停用|Device disabled",
            "设备已退役|Device retired",
            "设备已不在规则范围|Device is no longer in the rule scope",
            "sysadmin（批量 #12）|sysadmin (batch #12)",
            "任务记录读写失败，请查看服务端日志|Failed to read or write the job record; check the server log",
            "重放线程异常终止：java.lang.OutOfMemoryError|The replay thread stopped unexpectedly: java.lang.OutOfMemoryError",
            "报表内容缺失|Report content is missing"})
    void recognizedInEnglishAndUntouchedInChinese(String stored, String english) {
        assertThat(en.stored(stored)).isEqualTo(english);
        assertThat(zh.stored(stored)).isEqualTo(stored);
    }

    /** 中英文写法相同的、人写的、被旧版截断的：原样显示。 */
    @ParameterizedTest
    @ValueSource(strings = {"绕组温度 92 ℃ > 90 ℃", "sysadmin", "MANUAL", "offline", "现场处理完毕", "",
            "绕组温度 65 ℃ 持续 3 分", "绕组温度 65 ℃ 不满足 > 90 ℃ 持续 5 分",
            "绕组温度 65 ℃ 不满足 > 90 ℃ 持", "设备离线超过 很久 分钟", "仍未达标（当日值 12.5"})
    void unknownTextIsReturnedAsIs(String stored) {
        assertThat(en.stored(stored)).isEqualTo(stored);
    }

    @Test
    void nullStaysNull() {
        assertThat(en.stored(null)).isNull();
    }

    /** 测点名自己带有句式里的字样、花括号或单引号：参数不丢不变。 */
    @Test
    void awkwardPropertyNamesKeepTheirText() {
        assertThat(en.stored("昨日 当日累计 值 当日累计 5 kWh > 上限 4 kWh"))
                .isEqualTo("昨日 当日累计 值 daily total 5 kWh > upper limit 4 kWh");
        assertThat(en.stored("it's {0} 当日累计 5 > 上限 4")).isEqualTo("it's {0} daily total 5 > upper limit 4");
    }

    /** 每种句式都有两种语言的文字，且用占位样本能原样还原中文。 */
    @Test
    void languageTagFallsBackToChinese() {
        Texts texts = TestErrorMessages.texts();
        assertThat(texts.of(null).tag()).isEqualTo("zh-CN");
        assertThat(texts.of("fr").tag()).isEqualTo("zh-CN");
        assertThat(texts.of("en").tag()).isEqualTo("en");
        assertThat(texts.of("en").list("csv.alarm.header")).hasSameSizeAs(texts.of("zh-CN").list("csv.alarm.header"));
        assertThat(texts.of("en").list("csv.device.header")).hasSameSizeAs(texts.of("zh-CN").list("csv.device.header"));
        assertThat(texts.of("en").list("csv.telemetry.lead")).hasSameSizeAs(texts.of("zh-CN").list("csv.telemetry.lead"));
    }
}
