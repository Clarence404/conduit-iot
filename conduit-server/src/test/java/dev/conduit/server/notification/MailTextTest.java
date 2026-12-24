package dev.conduit.server.notification;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link MailText}（V0.6-C spec 3.4，由告警邮件迁出、告警与报表共用）：主题单行化与异常的简短说明。
 * 规则与 V0.5-B 原实现一致：主题去控制字符与 Unicode 行 / 段分隔符；异常说明去邮件地址与控制字符、截断到 200 个字符。
 */
class MailTextTest {

    @Test
    void oneLineReplacesControlCharactersAndLineSeparatorsWithSpaces() {
        assertThat(MailText.oneLine("温度\r\nBcc: x@example.test")).isEqualTo("温度  Bcc: x@example.test");
        assertThat(MailText.oneLine("1 号\u0000变压器\u2028\t\u2029\u007f\u0085")).isEqualTo("1 号 变压器     ");
        assertThat(MailText.oneLine("普通主题 · 设备")).isEqualTo("普通主题 · 设备");
        assertThat(MailText.oneLine("a\u0001b").codePoints().noneMatch(Character::isISOControl)).isTrue();
    }

    @Test
    void describeStripsAddressesAndControlCharacters() {
        String d = MailText.describe(new IllegalStateException("550 rejected <ops@example.test>\r\nnext"));
        assertThat(d).isEqualTo("IllegalStateException: 550 rejected <<address>>  next");
        assertThat(MailText.describe(new IOException())).isEqualTo("IOException");
    }

    @Test
    void describeTruncatesTo200Characters() {
        String d = MailText.describe(new RuntimeException("x".repeat(500)));
        assertThat(d).hasSize(200).startsWith("RuntimeException: xxx");
    }
}
