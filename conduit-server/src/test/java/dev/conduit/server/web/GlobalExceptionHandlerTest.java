package dev.conduit.server.web;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link GlobalExceptionHandler#handleApi}：异常附带的属性逐项写进 ProblemDetail，错误码照旧。 */
class GlobalExceptionHandlerTest {

    @Test
    void apiExceptionPropertiesAppearInProblem() {
        ApiException e = new ApiException(HttpStatus.CONFLICT, "版本冲突", "DASHBOARD_VERSION_CONFLICT")
                .with("version", 3);
        assertThat(e.properties()).containsEntry("version", 3);

        var response = new GlobalExceptionHandler().handleApi(e);

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        ProblemDetail body = response.getBody();
        assertThat(body.getDetail()).isEqualTo("版本冲突");
        assertThat(body.getProperties()).containsEntry("code", "DASHBOARD_VERSION_CONFLICT").containsEntry("version", 3);
    }

    @Test
    void exceptionWithoutPropertiesHasOnlyCode() {
        ApiException e = new ApiException(HttpStatus.BAD_REQUEST, "x", "INVALID_FILTER");
        assertThat(e.properties()).isEmpty();
        assertThat(new GlobalExceptionHandler().handleApi(e).getBody().getProperties())
                .containsOnlyKeys("code");
    }

    @Test
    void reservedKeysAreRejected() {
        ApiException e = new ApiException(HttpStatus.BAD_REQUEST, "x", "INVALID_FILTER");
        for (String k : new String[] {"type", "title", "status", "detail", "instance", "code"}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> e.with(k, 1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
