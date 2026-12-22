package dev.conduit.server.report;

import dev.conduit.server.export.ExportSupport;

import java.util.regex.Pattern;

/**
 * 报表文件名（V0.6-C spec 9.2）：附件与下载同名 {@code <名称>-<周期标签>.csv}。纯函数。
 */
public final class ReportFiles {

    /** Windows 不允许的字符与控制字符。 */
    private static final Pattern FORBIDDEN = Pattern.compile("[\\\\/:*?\"<>|\\p{Cntrl}]");

    private ReportFiles() {
    }

    /**
     * 文件名：名称中的 {@code \ / : * ? " < > |} 与控制字符换成 {@code _}，后接 {@code -<周期标签>.csv}。
     *
     * @param name        报表名称（取运行快照）
     * @param periodLabel 周期标签（如 {@code 2026-11}）
     */
    public static String fileName(String name, String periodLabel) {
        String safe = FORBIDDEN.matcher(name == null ? "" : name).replaceAll("_");
        return safe + "-" + FORBIDDEN.matcher(periodLabel).replaceAll("_") + ".csv";
    }

    /** {@code Content-Disposition} 头，与导出同一编码（{@link ExportSupport#contentDisposition}）。 */
    public static String contentDisposition(String fileName) {
        return ExportSupport.contentDisposition(fileName);
    }
}
