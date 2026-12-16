package dev.conduit.server.export;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link CsvWriter}（V0.6-B spec 4.1）：UTF-8 BOM、CRLF、RFC 4180 转义、公式注入前缀单引号、null 为空单元格。
 * 规则与前端 {@code utils/keysCsv} 一致。
 */
class CsvWriterTest {

    @Test
    void bomAndFormulaGuard() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CsvWriter csv = new CsvWriter(new OutputStreamWriter(bytes, StandardCharsets.UTF_8));
        csv.writeBom();
        csv.row(List.of("设备", "=1+1", "-5"));
        csv.row(Arrays.asList("a,b", "说\"明\"", "第一行\n第二行", null, ""));
        csv.flush();
        byte[] out = bytes.toByteArray();
        assertThat(Arrays.copyOf(out, 3)).containsExactly(0xEF, 0xBB, 0xBF);
        String text = new String(out, 3, out.length - 3, StandardCharsets.UTF_8);
        assertThat(text).isEqualTo("设备,'=1+1,'-5\r\n\"a,b\",\"说\"\"明\"\"\",\"第一行\n第二行\",,\r\n");
    }

    @Test
    void escapeCoversEveryFormulaStart() {
        assertThat(CsvWriter.escape("+1")).isEqualTo("'+1");
        assertThat(CsvWriter.escape("@SUM(A1)")).isEqualTo("'@SUM(A1)");
        assertThat(CsvWriter.escape("\tx")).isEqualTo("'\tx");
        // 回车开头：先加单引号，再因含回车整体加引号
        assertThat(CsvWriter.escape("\rx")).isEqualTo("\"'\rx\"");
        // 公式字符在中间不处理；以单引号开头的原样
        assertThat(CsvWriter.escape("a=1")).isEqualTo("a=1");
        assertThat(CsvWriter.escape("'x")).isEqualTo("'x");
        // 前缀单引号后再按 RFC 4180 加引号
        assertThat(CsvWriter.escape("=\"x\",1")).isEqualTo("\"'=\"\"x\"\",1\"");
        assertThat(CsvWriter.escape(null)).isEmpty();
        assertThat(CsvWriter.escape("12.5")).isEqualTo("12.5");
    }
}
