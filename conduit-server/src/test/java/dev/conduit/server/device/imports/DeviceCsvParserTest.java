package dev.conduit.server.device.imports;

import dev.conduit.server.device.imports.DeviceCsvParser.ParsedCsv;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** CSV 解析：Excel 导出格式（BOM、CRLF、引号）、行号、空行、非法 UTF-8、引号与列数错误、表头规则。 */
class DeviceCsvParserTest {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertInvalidCsv(byte[] content, String variant, Object... args) {
        assertThatThrownBy(() -> DeviceCsvParser.parse(content)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo("INVALID_CSV");
            assertThat(e.status().value()).isEqualTo(400);
            assertThat(e.messageKey()).isEqualTo("error.INVALID_CSV." + variant);
            assertThat(e.args()).containsExactly(args);
        });
    }

    @Test
    void excelExportWithBomCrlfAndQuotes() {
        String csv = "﻿name,siteCode,assetCode,deviceKey\r\n"
                + "\"1号表, 东\",site-a,,SN-0001\r\n"
                + "\"他说\"\"好\"\"\",,,\r\n";

        ParsedCsv parsed = DeviceCsvParser.parse(utf8(csv));

        assertThat(parsed.header()).containsExactly("name", "sitecode", "assetcode", "devicekey");
        assertThat(parsed.records()).hasSize(2);
        assertThat(parsed.records().get(0).line()).isEqualTo(2);
        assertThat(parsed.records().get(0).cells()).containsExactly("1号表, 东", "site-a", "", "SN-0001");
        assertThat(parsed.records().get(1).line()).isEqualTo(3);
        assertThat(parsed.records().get(1).cells()).containsExactly("他说\"好\"", "", "", "");
    }

    @Test
    void quotedNewlineKeepsStartLine() {
        String csv = "name\n\"第一行\n第二行\"\n普通\n";

        ParsedCsv parsed = DeviceCsvParser.parse(utf8(csv));

        assertThat(parsed.records()).hasSize(2);
        assertThat(parsed.records().get(0).line()).isEqualTo(2);
        assertThat(parsed.records().get(0).cells()).containsExactly("第一行\n第二行");
        // 引号内的换行占用了物理行，后一条记录的行号按物理行计
        assertThat(parsed.records().get(1).line()).isEqualTo(4);
    }

    @Test
    void blankLinesSkipped() {
        String csv = "\nname,deviceKey\n\n  \nA,\n\"\",\n,,\nB,k1\n";

        ParsedCsv parsed = DeviceCsvParser.parse(utf8(csv));

        assertThat(parsed.header()).containsExactly("name", "devicekey");
        // 带引号的空单元格不算空行（有意为之的空值），保留；全空且无引号的行跳过
        assertThat(parsed.records()).extracting(r -> r.cells().get(0)).containsExactly("A", "", "B");
        assertThat(parsed.records()).extracting(r -> r.line()).containsExactly(5, 6, 8);
    }

    @Test
    void invalidUtf8IsInvalidCsv() {
        byte[] bytes = {'n', 'a', 'm', 'e', '\n', (byte) 0xC3, (byte) 0x28, '\n'};

        assertInvalidCsv(bytes, "encoding");
    }

    @Test
    void unterminatedQuoteReportsLine() {
        assertInvalidCsv(utf8("name\nok\n\"没有结束\nx\ny\n"), "unclosedQuote", 3);
    }

    @Test
    void extraCellIsInvalidCsv() {
        assertInvalidCsv(utf8("name,siteCode\nA,s1\nB,s1,多余\n"), "tooManyCells", 3);
    }

    @Test
    void shortRowIsPaddedWithEmptyCells() {
        ParsedCsv parsed = DeviceCsvParser.parse(utf8("name,siteCode,deviceKey\nA\n"));

        assertThat(parsed.records().get(0).cells()).containsExactly("A", "", "");
    }

    @Test
    void duplicateHeaderIsInvalidCsv() {
        assertInvalidCsv(utf8("name,Name\nA,B\n"), "duplicateHeader", 1);
    }

    @Test
    void headerCaseAndSpaceInsensitive() {
        ParsedCsv parsed = DeviceCsvParser.parse(utf8(" NAME , SiteCode ,\tASSETCODE\nA, s1 ,\n"));

        assertThat(parsed.header()).containsExactly("name", "sitecode", "assetcode");
        assertThat(parsed.records().get(0).cells()).containsExactly("A", "s1", "");
    }

    @Test
    void junkAfterClosingQuoteIsInvalidCsv() {
        assertInvalidCsv(utf8("name\n\"abc\"def\n"), "charsAfterQuote", 2);
    }

    @Test
    void emptyContentHasNoHeaderAndNoRecords() {
        ParsedCsv parsed = DeviceCsvParser.parse(new byte[0]);

        assertThat(parsed.header()).isEqualTo(List.of());
        assertThat(parsed.records()).isEmpty();
    }

    @Test
    void lastRecordWithoutTrailingNewlineIsKept() {
        ParsedCsv parsed = DeviceCsvParser.parse(utf8("name\nA\nB"));

        assertThat(parsed.records()).hasSize(2);
        assertThat(parsed.records().get(1).cells()).containsExactly("B");
    }
}
