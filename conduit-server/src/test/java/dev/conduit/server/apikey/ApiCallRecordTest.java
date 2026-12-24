package dev.conduit.server.apikey;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** 调用记录的字段清洗：路径控制字符与长度、方法与来源 IP 不超过列宽。 */
class ApiCallRecordTest {

    @Test
    void controlCharactersReplaced() {
        assertThat(ApiCallRecord.sanitizePath("/api/v1/devices/a\u0007b")).isEqualTo("/api/v1/devices/a_b");
        assertThat(ApiCallRecord.sanitizePath("/a\u0000b\r\n\u2028")).isEqualTo("/a_b___");
    }

    @Test
    void truncatedTo256() {
        String uri = "/" + "a".repeat(299);
        assertThat(ApiCallRecord.sanitizePath(uri)).hasSize(256).isEqualTo(uri.substring(0, 256));
        assertThat(ApiCallRecord.sanitizePath("/short")).isEqualTo("/short");
    }

    @Test
    void methodAndIpFitColumns() {
        ApiCallRecord r = new ApiCallRecord(1L, 2, "PROPPATCHX", "/p", 200, 3, "f".repeat(80), Instant.EPOCH);
        assertThat(r.method()).hasSize(8);
        assertThat(r.clientIp()).hasSize(64);
    }
}
