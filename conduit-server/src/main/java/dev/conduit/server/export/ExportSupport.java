package dev.conduit.server.export;

import dev.conduit.server.web.ApiException;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/**
 * 三种 CSV 导出共用的规则（V0.6-B spec 4.1）：时区参数解析、文件名与响应头、时间列格式、行数上限错误，
 * 以及「开始写出之后出错只能中断连接」的写出流程（同 OTA 下载）。
 */
public final class ExportSupport {

    private static final Logger log = LoggerFactory.getLogger(ExportSupport.class);

    /** 缺省时区（参数 {@code tz} 缺省或空白时）。 */
    public static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private ExportSupport() {
    }

    /**
     * 解析 IANA 时区名（也接受 {@code UTC}、{@code +08:00} 等 {@link ZoneId#of} 认识的写法）。
     *
     * @param tz 请求参数，null 或空白取 {@link #DEFAULT_ZONE}
     * @throws ApiException 400 {@code INVALID_TIMEZONE}：不是合法时区
     */
    public static ZoneId zone(String tz) {
        if (tz == null || tz.isBlank()) {
            return DEFAULT_ZONE;
        }
        try {
            return ZoneId.of(tz.strip());
        } catch (DateTimeException e) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "时区不合法: " + tz, "INVALID_TIMEZONE");
        }
    }

    /** 同 {@link #attachment(HttpServletResponse, String, Instant, ZoneId)}，文件名时刻按 {@link #DEFAULT_ZONE}。 */
    public static void attachment(HttpServletResponse response, String baseName, Instant now) {
        attachment(response, baseName, now, DEFAULT_ZONE);
    }

    /**
     * 设置 CSV 下载的响应头：{@code text/csv; charset=UTF-8}、{@code Cache-Control: no-store}、
     * {@code Content-Disposition: attachment; filename*=UTF-8''<百分号编码>}，文件名形如 {@code 设备-20261216093000.csv}。
     * 必须在全部校验通过、开始写出之前调用：响应预设了 text/csv 后，异常处理器无法再写 problem+json。
     *
     * @param baseName 文件名主体（如 {@code 设备}、{@code 历史-<deviceKey>}），后接 {@code -yyyyMMddHHmmss.csv}
     * @param now      文件名中的时刻
     * @param zone     文件名时刻所用时区（与导出内容的时区一致）
     */
    public static void attachment(HttpServletResponse response, String baseName, Instant now, ZoneId zone) {
        attachment(response, baseName + "-" + FILE_STAMP.format(now.atZone(zone)) + ".csv");
    }

    /**
     * 设置 CSV 下载的响应头（同上），文件名由调用方给出完整的名字（V0.6-C 报表文件 {@code <名称>-<周期标签>.csv}）。
     * 调用时机同上：全部校验通过、开始写出之前。
     *
     * @param fileName 完整文件名（含 .csv），调用方已去掉不允许的字符
     */
    public static void attachment(HttpServletResponse response, String fileName) {
        response.setContentType("text/csv");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(fileName));
    }

    /** {@code Content-Disposition} 头：{@code attachment; filename*=UTF-8''<RFC 5987 百分号编码>}。 */
    public static String contentDisposition(String fileName) {
        // URLEncoder 按表单编码把空格写成 +，filename* 需要 RFC 5987 的 %20
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        return "attachment; filename*=UTF-8''" + encoded;
    }

    /**
     * 时间列：转到给定时区、截到毫秒的 ISO-8601（带偏移，如 {@code 2026-12-16T09:30:00+08:00}）。null 返回 null（空单元格）。
     */
    public static String time(OffsetDateTime t, ZoneId zone) {
        return t == null ? null : DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                t.atZoneSameInstant(zone).toOffsetDateTime().truncatedTo(ChronoUnit.MILLIS));
    }

    /** 同 {@link #time(OffsetDateTime, ZoneId)}，输入为毫秒时间戳。 */
    public static String time(long epochMillis, ZoneId zone) {
        return time(OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), zone), zone);
    }

    /**
     * 行数超过上限：400 {@code EXPORT_TOO_LARGE}，带 {@code total} 与 {@code limit}。须在写出任何字节之前抛出。
     */
    public static ApiException tooLarge(long total, int limit) {
        return ApiException.legacy(HttpStatus.BAD_REQUEST,
                "导出行数 " + total + " 超过上限 " + limit + "，请缩小筛选范围", "EXPORT_TOO_LARGE")
                .with("total", total).with("limit", limit);
    }

    /** 写出 CSV 正文（BOM 已写），返回数据行数（不含表头）。 */
    @FunctionalInterface
    public interface Body {
        long write(CsvWriter csv) throws IOException;
    }

    /**
     * 写出流程：以 UTF-8、64 KiB 缓冲包装响应输出流，写 BOM 与正文后刷出，记一行 INFO（类型、行数、耗时、操作人，不记内容）。
     * 调用前须已完成全部校验并设好响应头（{@link #attachment}）。
     * <ul>
     *   <li>客户端中途断开（{@link IOException}）：记 INFO 后正常返回。</li>
     *   <li>其他错误（查询失败、Redis 失败等）：响应可能已提交，不能再改状态码或追加错误 JSON，记 ERROR（含堆栈）并抛
     *   不带 cause 的 {@link ExportAbortedException}（全局处理器经标记接口 {@link dev.conduit.server.web.StreamAbortedException} 原样重抛），由容器中断连接，客户端得到不完整的响应。</li>
     * </ul>
     *
     * @param type    导出类型（日志用：device / alarm / history）
     * @param user    操作人用户名（日志用）
     * @param started 开始时刻（{@link System#nanoTime()}），含计数与校验的耗时
     */
    public static void write(HttpServletResponse response, String type, String user, long started, Body body) {
        write(response, type, "", user, started, body);
    }

    /**
     * 同 {@link #write(HttpServletResponse, String, String, long, Body)}，INFO 另带一段说明（如历史导出的
     * {@code  deviceKey=… bucket=…}，以空格开头），不得含导出内容。
     */
    public static void write(HttpServletResponse response, String type, String detail, String user, long started,
                             Body body) {
        long rows = 0;
        try {
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(response.getOutputStream(), StandardCharsets.UTF_8), 64 * 1024);
            rows = writeTo(writer, body);
        } catch (IOException e) {
            log.info("Export aborted by client: type={}{} user={} millis={}", type, detail, user, millis(started));
            log.debug("Export client abort: {}", e.toString());
            return;
        } catch (RuntimeException e) {
            log.error("Export aborted mid-stream: type={}{} user={} millis={}", type, detail, user, millis(started), e);
            throw new ExportAbortedException(type);
        }
        log.info("Export: type={}{} rows={} millis={} user={}", type, detail, rows, millis(started), user);
    }

    /**
     * 与 HTTP 无关的写出（V0.6-C spec 3.4，HTTP 导出与报表生成共用）：在 {@code out} 上写 BOM、正文，再刷出。
     * 不记日志、不处理异常，由调用方决定出错时的处理（HTTP 导出中断连接，报表按失败分类重试）。
     *
     * @param out  以 UTF-8 编码的 Writer（宜带缓冲）；本方法只刷出、不关闭
     * @param body 写表头与各行
     * @return {@code body} 返回的数据行数（不含表头）
     * @throws IOException 写出失败（如客户端断开）
     */
    public static long writeTo(Writer out, Body body) throws IOException {
        CsvWriter csv = new CsvWriter(out);
        csv.writeBom();
        long rows = body.write(csv);
        csv.flush();
        return rows;
    }

    /**
     * 开始写出后无法完成时中断连接（V0.6-C 报表下载复用）：返回 {@link ExportAbortedException}，调用方先记日志再抛出。
     * 响应已提交时容器断开连接，客户端得到不完整的响应（而不是 200 加截断的文件）；尚未提交时容器丢弃缓冲并返回 500。
     *
     * @param type 类型（异常消息用）
     */
    public static RuntimeException aborted(String type) {
        return new ExportAbortedException(type);
    }

    private static long millis(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    /**
     * 开始写出后无法完成导出。<b>故意不带 cause</b>：Spring MVC 的 {@code @ExceptionHandler} 会沿 cause 链匹配，若带着
     * {@code ApiException} 等原始异常，全局处理器会在 CSV 之后追加 problem+json。原始异常已在抛出前以 ERROR（含堆栈）记录。
     * 实现标记接口 {@link dev.conduit.server.web.StreamAbortedException}：全局兜底处理器原样重抛、不转换也不再记日志，
     * 抛到容器后响应已提交，容器立即断开连接；尚未提交（缓冲未刷出）时容器丢弃缓冲并返回 500。
     */
    static class ExportAbortedException extends RuntimeException implements dev.conduit.server.web.StreamAbortedException {
        ExportAbortedException(String type) {
            super("Export aborted: " + type);
        }
    }
}
