package dev.conduit.server.report;

import dev.conduit.server.export.ExportSupport;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link ReportContent}：边写边 gzip、按未压缩字节计数（含 BOM）、超限中止、解压还原。 */
class ReportContentTest {

    @Test
    void countsUncompressedBytesIncludingBomAndInflates() throws Exception {
        ReportContent content = new ReportContent(1024);
        long rows = ExportSupport.writeTo(content.writer(), csv -> {
            csv.row(List.of("表头"));
            return 0;
        });

        byte[] expected = ("\uFEFF表头\r\n").getBytes(StandardCharsets.UTF_8);
        assertThat(rows).isZero();
        assertThat(content.uncompressedBytes()).isEqualTo(expected.length).isEqualTo(3 + 6 + 2);
        byte[] gz = content.gzipped();
        assertThat(gz[0]).isEqualTo((byte) 0x1f);
        assertThat(gz[1]).isEqualTo((byte) 0x8b);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ReportContent.inflateTo(gz, out);
        assertThat(out.toByteArray()).isEqualTo(expected);
        // 再次取压缩内容结果不变
        assertThat(content.gzipped()).isEqualTo(gz);
    }

    @Test
    void overLimitThrowsTooLarge() throws Exception {
        ReportContent content = new ReportContent(100);
        Writer w = content.writer();
        w.write("a".repeat(100));
        w.flush();
        assertThat(content.uncompressedBytes()).isEqualTo(100);
        assertThatThrownBy(() -> {
            w.write("b");
            w.flush();
        }).isInstanceOfSatisfying(ReportContent.TooLargeException.class,
                e -> assertThat(e.bytes()).isGreaterThan(100));
    }
}
