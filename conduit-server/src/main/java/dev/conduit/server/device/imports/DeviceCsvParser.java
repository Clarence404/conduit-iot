package dev.conduit.server.device.imports;

import dev.conduit.server.web.ApiException;
import org.springframework.http.HttpStatus;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 设备导入用的 CSV 解析器：严格 UTF-8（可带 BOM）、RFC 4180（逗号分隔、双引号转义、引号内可含换行与逗号）。
 * 不做任何业务校验，只负责把字节切成「表头 + 带起始行号的记录」；结构错误一律抛 400 INVALID_CSV 并带行号。
 * 不记录文件内容（单元格可能含设备标识）。
 */
public final class DeviceCsvParser {

    private DeviceCsvParser() {
    }

    /**
     * 解析结果。
     *
     * @param header  表头：每个单元格去首尾空白并转小写（列名不区分大小写）；文件没有任何非空行时为空列表
     * @param records 数据记录（不含表头），按文件顺序
     */
    public record ParsedCsv(List<String> header, List<CsvRecord> records) {
    }

    /**
     * 一条数据记录。
     *
     * @param line  记录起始的物理行号（表头为第 1 行；引号内换行的记录取第一行）
     * @param cells 单元格（已去首尾空白）；个数与表头相同，不足的按空串补齐
     */
    public record CsvRecord(int line, List<String> cells) {
    }

    /**
     * 解析 CSV 字节。空行（全部单元格为空且没有引号）跳过；第一条非空行为表头。
     *
     * @throws ApiException 400 INVALID_CSV：不是合法 UTF-8、引号未闭合、引号后跟了多余字符、单元格多于表头、表头列名重复
     */
    public static ParsedCsv parse(byte[] content) {
        String text = decode(content);
        List<RawRecord> raw = tokenize(text);

        List<String> header = List.of();
        List<CsvRecord> records = new ArrayList<>();
        boolean headerRead = false;
        for (RawRecord r : raw) {
            if (r.blank()) {
                continue;
            }
            if (!headerRead) {
                header = normalizeHeader(r);
                headerRead = true;
                continue;
            }
            if (r.cells().size() > header.size()) {
                throw invalid(r.line(), "单元格数量多于表头");
            }
            List<String> cells = new ArrayList<>(r.cells());
            while (cells.size() < header.size()) {
                cells.add("");
            }
            records.add(new CsvRecord(r.line(), List.copyOf(cells)));
        }
        return new ParsedCsv(header, records);
    }

    /** 表头：去空白转小写，重复（不区分大小写）抛 INVALID_CSV。 */
    private static List<String> normalizeHeader(RawRecord r) {
        List<String> header = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String cell : r.cells()) {
            String name = cell.toLowerCase(Locale.ROOT);
            if (!seen.add(name)) {
                throw invalid(r.line(), "表头列名重复");
            }
            header.add(name);
        }
        return List.copyOf(header);
    }

    /** 严格解码 UTF-8（非法字节抛 INVALID_CSV）并去掉开头的 BOM。 */
    private static String decode(byte[] content) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content)).toString();
            return !text.isEmpty() && text.charAt(0) == '\uFEFF' ? text.substring(1) : text;
        } catch (CharacterCodingException e) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "文件不是合法的 UTF-8 编码，请另存为 UTF-8 的 CSV", "INVALID_CSV");
        }
    }

    /** 词法层的一条记录：起始行号、单元格、是否全空且无引号。 */
    private record RawRecord(int line, List<String> cells, boolean blank) {
    }

    /** RFC 4180 状态机：把文本切成记录。行结束符为 CRLF、LF 或单独的 CR；引号内的换行属于单元格。 */
    private static List<RawRecord> tokenize(String text) {
        List<RawRecord> out = new ArrayList<>();
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean anyQuoted = false;   // 当前记录里有引号单元格
        boolean cellQuoted = false;  // 当前单元格已读完引号部分
        int line = 1;                // 当前物理行号
        int recordLine = 1;          // 当前记录的起始行号
        boolean pending = false;     // 当前记录是否已有内容（含刚读过逗号）
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c == '"' && !cellQuoted && cell.toString().isBlank()) {
                // 单元格以引号开头（前面只有空白）：读到配对的结束引号，两个连续引号表示一个引号
                cell.setLength(0);
                anyQuoted = true;
                pending = true;
                int startLine = line;
                i++;
                boolean closed = false;
                while (i < n) {
                    char q = text.charAt(i);
                    if (q == '"') {
                        if (i + 1 < n && text.charAt(i + 1) == '"') {
                            cell.append('"');
                            i += 2;
                            continue;
                        }
                        closed = true;
                        i++;
                        break;
                    }
                    if (q == '\r') {
                        if (i + 1 < n && text.charAt(i + 1) == '\n') {
                            i++;
                        }
                        cell.append('\n');
                        line++;
                        i++;
                        continue;
                    }
                    if (q == '\n') {
                        line++;
                    }
                    cell.append(q);
                    i++;
                }
                if (!closed) {
                    throw invalid(startLine, "引号未闭合");
                }
                // 结束引号之后只允许空白，随后必须是逗号或行尾
                while (i < n && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) {
                    i++;
                }
                if (i < n && text.charAt(i) != ',' && text.charAt(i) != '\r' && text.charAt(i) != '\n') {
                    throw invalid(line, "引号后出现多余字符");
                }
                cellQuoted = true;
                continue;
            }
            if (c == ',') {
                cells.add(cell.toString().strip());
                cell.setLength(0);
                cellQuoted = false;
                pending = true;
                i++;
                continue;
            }
            if (c == '\r' || c == '\n') {
                if (c == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') {
                    i++;
                }
                i++;
                cells.add(cell.toString().strip());
                out.add(record(recordLine, cells, anyQuoted));
                cells = new ArrayList<>();
                cell.setLength(0);
                cellQuoted = false;
                anyQuoted = false;
                pending = false;
                line++;
                recordLine = line;
                continue;
            }
            cell.append(c);
            pending = true;
            i++;
        }
        if (pending || !cells.isEmpty()) {
            cells.add(cell.toString().strip());
            out.add(record(recordLine, cells, anyQuoted));
        }
        return out;
    }

    private static RawRecord record(int line, List<String> cells, boolean anyQuoted) {
        boolean blank = !anyQuoted && cells.stream().allMatch(String::isEmpty);
        return new RawRecord(line, List.copyOf(cells), blank);
    }

    private static ApiException invalid(int line, String reason) {
        return ApiException.legacy(HttpStatus.BAD_REQUEST, "CSV 第 " + line + " 行：" + reason, "INVALID_CSV");
    }
}
