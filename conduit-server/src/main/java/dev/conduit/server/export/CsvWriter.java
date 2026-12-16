package dev.conduit.server.export;

import java.io.IOException;
import java.io.Writer;
import java.util.List;

/**
 * 导出 CSV 的逐行写出器（V0.6-B spec 4.1）：UTF-8 BOM（Excel 直接打开中文不乱码）、每行以 CRLF 结束、按 RFC 4180 转义。
 * 以 {@code =} {@code +} {@code -} {@code @}、制表符、回车开头的单元格前加单引号，防止表格软件把内容当公式执行；
 * 例外：整格是一个数（{@link #NUMBER}，如 {@code -5}、{@code +1.5e3}）时不加，Excel 仍按数值读入。{@code -2+3}、
 * {@code -1+cmd|...} 不是单个数，照常加前缀。导入模板与密钥文件由前端 {@code utils/keysCsv} 生成，那里没有数值单元格，不需要此例外。null 写为空单元格（缺测不写 0）。
 * <p>不做缓冲与字符编码：调用方传入以 UTF-8 编码、带缓冲的 {@link Writer}。非线程安全。
 */
public class CsvWriter {

    private static final char BOM = '\uFEFF';
    private static final String CRLF = "\r\n";

    /** 整格为一个十进制数（可带正负号、小数与指数）：不当作公式，不加前缀。 */
    static final java.util.regex.Pattern NUMBER =
            java.util.regex.Pattern.compile("[+-]?(\\d+(\\.\\d+)?|\\.\\d+)([eE][+-]?\\d+)?");

    private final Writer out;

    /** @param out 目标；须以 UTF-8 编码 */
    public CsvWriter(Writer out) {
        this.out = out;
    }

    /** 写 UTF-8 BOM；须在第一行之前调用。 */
    public void writeBom() throws IOException {
        out.write(BOM);
    }

    /**
     * 写一行：各单元格经 {@link #escape} 后以逗号连接，行尾 CRLF。
     *
     * @param cells 单元格，元素可为 null（空单元格）
     */
    public void row(List<String> cells) throws IOException {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                out.write(',');
            }
            out.write(escape(cells.get(i)));
        }
        out.write(CRLF);
    }

    /** 刷出底层 Writer。 */
    public void flush() throws IOException {
        out.flush();
    }

    /**
     * 单元格转义：先防公式注入（以公式字符开头、且整格不是一个数的加前缀单引号），再按 RFC 4180 处理——含逗号、双引号、回车或换行的整体加双引号，
     * 内部双引号加倍。null 返回空串。
     */
    public static String escape(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String v = value;
        char first = v.charAt(0);
        if ((first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r')
                && !NUMBER.matcher(v).matches()) {
            v = "'" + v;
        }
        boolean quote = false;
        for (int i = 0; i < v.length() && !quote; i++) {
            char c = v.charAt(i);
            quote = c == ',' || c == '"' || c == '\r' || c == '\n';
        }
        return quote ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }
}
