package dev.conduit.server.report;

import dev.conduit.server.web.ApiException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 报表时区校验（V0.6-C spec 4.1）：只收地区 ID 与 {@code UTC} / {@code Etc/UTC}，缺省 Asia/Shanghai。 */
class ReportZonesTest {

    @ParameterizedTest
    @ValueSource(strings = {"Asia/Shanghai", "Europe/Berlin", "UTC", "Etc/UTC", "America/Argentina/Buenos_Aires"})
    void regionIdsAccepted(String tz) {
        assertThat(ReportZones.parse(tz)).isEqualTo(ZoneId.of(tz));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void blankDefaultsToShanghai(String tz) {
        assertThat(ReportZones.parse(tz)).isEqualTo(ZoneId.of("Asia/Shanghai"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"+08:00", "UTC+8", "GMT+8", "GMT", "Etc/GMT-8", "Mars/Base", "Z", "EST"})
    void offsetsAndUnknownRejected(String tz) {
        assertThatThrownBy(() -> ReportZones.parse(tz)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(e.code()).isEqualTo("INVALID_TIMEZONE");
        });
    }
}
