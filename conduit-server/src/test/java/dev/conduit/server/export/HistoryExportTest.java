package dev.conduit.server.export;

import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link HistoryExporter} 的纯函数部分（V0.6-B spec 4.4）：桶参数与桶数预估（列头与单元格见 {@link HistoryCellsTest}）。 */
class HistoryExportTest {

    @Test
    void bucketParameter() {
        assertThat(HistoryExporter.parseBucket(null)).isNull();
        assertThat(HistoryExporter.parseBucket("")).isNull();
        assertThat(HistoryExporter.parseBucket("raw")).isNull();
        assertThat(HistoryExporter.parseBucket("1m")).isEqualTo(Duration.ofMinutes(1));
        assertThat(HistoryExporter.parseBucket("5m")).isEqualTo(Duration.ofMinutes(5));
        assertThat(HistoryExporter.parseBucket("15m")).isEqualTo(Duration.ofMinutes(15));
        assertThat(HistoryExporter.parseBucket("1h")).isEqualTo(Duration.ofHours(1));
        assertThat(HistoryExporter.parseBucket("1d")).isEqualTo(Duration.ofDays(1));
        for (String bad : new String[]{"2m", "RAW", "1M", "60s", " 1m"}) {
            assertThatThrownBy(() -> HistoryExporter.parseBucket(bad)).isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(e.code()).isEqualTo("INVALID_BUCKET");
            });
        }
    }

    @Test
    void estimateBucketsCountsFromTheFlooredFirstBucket() {
        assertThat(HistoryExporter.estimateBuckets(0, 86_400_000, Duration.ofMinutes(15))).isEqualTo(96);
        // 起点不在桶边界：首桶从 0 起，[0, 3_600_001) 共 13 个 5 分钟桶
        assertThat(HistoryExporter.estimateBuckets(1, 3_600_001, Duration.ofMinutes(5))).isEqualTo(13);
        assertThat(HistoryExporter.estimateBuckets(60_000, 120_000, Duration.ofMinutes(1))).isEqualTo(1);
        assertThat(HistoryExporter.estimateBuckets(0, 30L * 86_400_000, Duration.ofDays(1))).isEqualTo(30);
    }

}
