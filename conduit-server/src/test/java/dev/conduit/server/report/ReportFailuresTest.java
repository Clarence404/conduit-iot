package dev.conduit.server.report;

import dev.conduit.server.report.ReportFailures.Kind;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link ReportFailures}：失败分类（spec 5.4）与退避（1 分钟起翻倍、封顶 30 分钟）。 */
class ReportFailuresTest {

    @Test
    void retryable() {
        assertThat(ReportFailures.classify(ApiException.legacy(HttpStatus.SERVICE_UNAVAILABLE, "时序库暂不可用")))
                .isEqualTo(Kind.RETRYABLE);
        assertThat(ReportFailures.classify(new IOException("broken pipe"))).isEqualTo(Kind.RETRYABLE);
        assertThat(ReportFailures.classify(new SocketTimeoutException("read timed out"))).isEqualTo(Kind.RETRYABLE);
        assertThat(ReportFailures.classify(new QueryTimeoutException("canceling statement"))).isEqualTo(Kind.RETRYABLE);
        assertThat(ReportFailures.classify(new TransientDataAccessResourceException("connection reset")))
                .isEqualTo(Kind.RETRYABLE);
        assertThat(ReportFailures.classify(new IllegalStateException("unexpected"))).isEqualTo(Kind.RETRYABLE);
        assertThat(ReportFailures.classify(new UncheckedIOException(new IOException("x")))).isEqualTo(Kind.RETRYABLE);
    }

    @Test
    void queryErrors() {
        assertThat(ReportFailures.classify(ApiException.legacy(HttpStatus.BAD_REQUEST, "扫描上限", "HISTORY_SCAN_LIMIT")))
                .isEqualTo(Kind.QUERY_ERROR);
        assertThat(ReportFailures.classify(ApiException.legacy(HttpStatus.INTERNAL_SERVER_ERROR, "历史查询失败")))
                .isEqualTo(Kind.QUERY_ERROR);
        // 包在其他异常里同样识别
        assertThat(ReportFailures.classify(new IllegalStateException("wrap",
                ApiException.legacy(HttpStatus.BAD_REQUEST, "bad")))).isEqualTo(Kind.QUERY_ERROR);
    }

    @Test
    void backoffDoublesAndCaps() {
        assertThat(ReportFailures.backoff(1)).isEqualTo(Duration.ofMinutes(1));
        assertThat(ReportFailures.backoff(2)).isEqualTo(Duration.ofMinutes(2));
        assertThat(ReportFailures.backoff(3)).isEqualTo(Duration.ofMinutes(4));
        assertThat(ReportFailures.backoff(4)).isEqualTo(Duration.ofMinutes(8));
        assertThat(ReportFailures.backoff(5)).isEqualTo(Duration.ofMinutes(16));
        assertThat(ReportFailures.backoff(6)).isEqualTo(Duration.ofMinutes(30));
        assertThat(ReportFailures.backoff(40)).isEqualTo(Duration.ofMinutes(30));
        assertThat(ReportFailures.MAX_ATTEMPTS).isEqualTo(5);
    }
}
