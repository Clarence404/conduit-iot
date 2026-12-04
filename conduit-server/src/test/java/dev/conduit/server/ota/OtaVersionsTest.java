package dev.conduit.server.ota;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 固件版本号与上传文件名规则（spec 第 3 节）。 */
class OtaVersionsTest {

    @Test
    void validVersions() {
        assertThat(OtaVersions.valid("1.2.0")).isTrue();
        assertThat(OtaVersions.valid("v2+build.7")).isTrue();
        assertThat(OtaVersions.valid("1")).isTrue();
        assertThat(OtaVersions.valid("a".repeat(32))).isTrue();
        assertThat(OtaVersions.valid("1.0.0-rc_1")).isTrue();
    }

    @Test
    void invalidVersions() {
        assertThat(OtaVersions.valid(null)).isFalse();
        assertThat(OtaVersions.valid("")).isFalse();
        assertThat(OtaVersions.valid("a".repeat(33))).isFalse();
        assertThat(OtaVersions.valid("-1")).isFalse();
        assertThat(OtaVersions.valid(".1")).isFalse();
        assertThat(OtaVersions.valid("1.0 beta")).isFalse();
        assertThat(OtaVersions.valid("1.0\u0000")).isFalse();
        assertThat(OtaVersions.valid("版本1")).isFalse();
    }

    @Test
    void sanitizeFileNameStripsPathAndControlChars() {
        assertThat(OtaVersions.sanitizeFileName("C:\\fw\\a\u0001.bin")).isEqualTo("a_.bin");
        assertThat(OtaVersions.sanitizeFileName("/tmp/x/fw.bin")).isEqualTo("fw.bin");
        assertThat(OtaVersions.sanitizeFileName("固件\t1.bin")).isEqualTo("固件_1.bin");
        assertThat(OtaVersions.sanitizeFileName(null)).isEmpty();
        assertThat(OtaVersions.sanitizeFileName("dir/")).isEmpty();
    }

    @Test
    void sanitizeFileNameTruncatesTo128() {
        assertThat(OtaVersions.sanitizeFileName("a".repeat(300))).hasSize(128);
        // 按码点计数（与 PostgreSQL varchar(128) 的字符数一致），不拆开代理对
        String emoji = "\uD83D\uDE00";
        assertThat(OtaVersions.sanitizeFileName("a".repeat(127) + emoji + "b")).isEqualTo("a".repeat(127) + emoji);
        assertThat(OtaVersions.sanitizeFileName("a".repeat(128) + emoji)).isEqualTo("a".repeat(128));
    }
}
