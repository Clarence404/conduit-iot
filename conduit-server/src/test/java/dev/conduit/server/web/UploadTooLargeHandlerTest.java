package dev.conduit.server.web;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import static org.assertj.core.api.Assertions.assertThat;

/** multipart 超限映射为 400 FILE_TOO_LARGE（而不是基类默认的 413）。 */
class UploadTooLargeHandlerTest {

    @Test
    void maxUploadSizeIsMappedToFileTooLarge() {
        var response = new GlobalExceptionHandler().handleMaxUploadSizeExceededException(
                new MaxUploadSizeExceededException(2 * 1024 * 1024), new HttpHeaders(), HttpStatus.PAYLOAD_TOO_LARGE,
                new ServletWebRequest(new MockHttpServletRequest()));

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        ProblemDetail body = (ProblemDetail) response.getBody();
        assertThat(body.getProperties()).containsEntry("code", "FILE_TOO_LARGE");
    }
}
