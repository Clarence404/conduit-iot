package dev.conduit.server.export;

import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link ExportSupport}（V0.6-B spec 4.1）：时区解析、文件名与响应头、时间列格式。 */
class ExportSupportTest {

    @Test
    void zoneDefaultsToShanghaiAndRejectsInvalid() {
        assertThat(ExportSupport.zone(null)).isEqualTo(ZoneId.of("Asia/Shanghai"));
        assertThat(ExportSupport.zone(" ")).isEqualTo(ZoneId.of("Asia/Shanghai"));
        assertThat(ExportSupport.zone("Europe/Berlin")).isEqualTo(ZoneId.of("Europe/Berlin"));
        for (String bad : new String[]{"Mars/Base", "not a zone", "../etc"}) {
            assertThatThrownBy(() -> ExportSupport.zone(bad)).isInstanceOf(ApiException.class)
                    .satisfies(e -> {
                        ApiException a = (ApiException) e;
                        assertThat(a.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                        assertThat(a.code()).isEqualTo("INVALID_TIMEZONE");
                    });
        }
    }

    @Test
    void attachmentFileNameIsPercentEncodedUtf8() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        ExportSupport.attachment(response, "设备", Instant.parse("2026-12-16T01:30:00Z"));
        assertThat(response.getHeader("Content-Disposition"))
                .isEqualTo("attachment; filename*=UTF-8''%E8%AE%BE%E5%A4%87-20261216093000.csv");
        assertThat(response.getContentType()).isEqualTo("text/csv;charset=UTF-8");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    void attachmentUsesRequestedZoneAndEncodesSpecialCharacters() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        ExportSupport.attachment(response, "历史-dk a+b", Instant.parse("2026-12-16T01:30:00Z"), ZoneOffset.UTC);
        assertThat(response.getHeader("Content-Disposition"))
                .isEqualTo("attachment; filename*=UTF-8''%E5%8E%86%E5%8F%B2-dk%20a%2Bb-20261216013000.csv");
    }

    @Test
    void timeIsIsoWithOffsetInZone() {
        OffsetDateTime t = OffsetDateTime.parse("2026-12-16T01:30:00.123456Z");
        assertThat(ExportSupport.time(t, ZoneId.of("Asia/Shanghai"))).isEqualTo("2026-12-16T09:30:00.123+08:00");
        assertThat(ExportSupport.time(OffsetDateTime.parse("2026-12-16T01:30:00Z"), ZoneId.of("Asia/Shanghai")))
                .isEqualTo("2026-12-16T09:30:00+08:00");
        assertThat(ExportSupport.time(null, ZoneOffset.UTC)).isNull();
        assertThat(ExportSupport.time(1_765_848_600_000L, ZoneId.of("Asia/Shanghai")))
                .isEqualTo("2025-12-16T09:30:00+08:00");
    }
}
