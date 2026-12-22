package dev.conduit.server.report;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link ReportFiles}：文件名清洗（Windows 不允许的字符与控制字符）与 RFC 5987 的 Content-Disposition。 */
class ReportFilesTest {

    @Test
    void fileNameReplacesForbiddenCharacters() {
        assertThat(ReportFiles.fileName("a\\b/c:d*e?f\"g<h>i|j\u0001", "2026-11"))
                .isEqualTo("a_b_c_d_e_f_g_h_i_j_-2026-11.csv");
        assertThat(ReportFiles.fileName("光伏日报", "2026-12-07~2026-12-13"))
                .isEqualTo("光伏日报-2026-12-07~2026-12-13.csv");
    }

    @Test
    void contentDispositionIsRfc5987() {
        assertThat(ReportFiles.contentDisposition("日 报-2026-11.csv"))
                .isEqualTo("attachment; filename*=UTF-8''%E6%97%A5%20%E6%8A%A5-2026-11.csv");
    }
}
