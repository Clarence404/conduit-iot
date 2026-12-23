package dev.conduit.server.replay;

import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ReplayRequest 校验单元测试：必填、取值范围、from < to、跨度上限 6 小时。 */
class ReplayRequestTest {

    /** 400 INVALID_REQUEST，目录键与参数如期（国际化 A：异常不带文字，文字由目录按请求语言生成）。 */
    private static void expectBadRequest(Long from, Long to, String key, Object... args) {
        assertThatThrownBy(() -> new ReplayRequest(from, to).validated())
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.code()).isEqualTo("INVALID_REQUEST");
                    assertThat(e.messageKey()).isEqualTo(key);
                    assertThat(e.args()).containsExactly(args);
                });
    }

    @Test
    void acceptsARangeWithinTheSpanLimit() {
        ReplayRequest request = new ReplayRequest(1760400000000L, 1760400000000L + ReplayRequest.MAX_SPAN_MILLIS);

        assertThat(request.validated()).isSameAs(request);
    }

    @Test
    void rejectsMissingBounds() {
        expectBadRequest(null, 1760400000000L, "error.INVALID_REQUEST.fieldRequired", "from");
        expectBadRequest(1760400000000L, null, "error.INVALID_REQUEST.fieldRequired", "to");
    }

    @Test
    void rejectsAnEmptyOrInvertedRange() {
        expectBadRequest(1760400000000L, 1760400000000L, "error.INVALID_REQUEST.replayRangeOrder");
        expectBadRequest(1760400000001L, 1760400000000L, "error.INVALID_REQUEST.replayRangeOrder");
    }

    @Test
    void rejectsBoundsOutsideTheAllowedMillisecondRange() {
        expectBadRequest(-1L, 1760400000000L, "error.INVALID_REQUEST.millisRange", "from", ReplayRequest.MAX_MILLIS);
        expectBadRequest(0L, ReplayRequest.MAX_MILLIS + 1, "error.INVALID_REQUEST.millisRange", "to", ReplayRequest.MAX_MILLIS);
    }

    @Test
    void rejectsASpanLongerThanSixHours() {
        expectBadRequest(0L, ReplayRequest.MAX_SPAN_MILLIS + 1, "error.INVALID_REQUEST.replaySpan");
    }
}
