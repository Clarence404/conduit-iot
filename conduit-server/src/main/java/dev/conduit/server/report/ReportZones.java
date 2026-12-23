package dev.conduit.server.report;

import dev.conduit.server.export.ExportSupport;
import dev.conduit.server.web.ApiException;
import org.springframework.http.HttpStatus;

import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * 报表计划的时区校验（V0.6-C spec 4.1，实施时裁定）。包装 {@link ExportSupport#zone}（导出照旧接受固定偏移，不改它）：
 * 只接受地区 ID（{@code Area/City}）与 {@code UTC}、{@code Etc/UTC}；拒绝固定偏移（{@code +08:00}、{@code UTC+8}、
 * {@code GMT+8}）、{@code GMT}、短 ID（{@code EST}）与其他 {@code Etc/*}（如 {@code Etc/GMT-8}，符号与直觉相反，易配错）。
 * 原因：报表按本地日与夏令时对齐周期，固定偏移的计划在夏令时地区会整小时错位。
 */
public final class ReportZones {

    /** 缺省时区。 */
    public static final ZoneId DEFAULT = ExportSupport.DEFAULT_ZONE;

    private ReportZones() {
    }

    /**
     * 解析计划时区。
     *
     * @param tz IANA 地区名；null 或空白返回 {@link #DEFAULT}
     * @return 时区（ID 与输入去首尾空白后相同）
     * @throws ApiException 400 {@code INVALID_TIMEZONE}
     */
    public static ZoneId parse(String tz) {
        if (tz == null || tz.isBlank()) {
            return DEFAULT;
        }
        ZoneId zone = ExportSupport.zone(tz);
        String id = zone.getId();
        boolean accepted = !(zone instanceof ZoneOffset)
                && (id.equals("UTC") || id.equals("Etc/UTC") || (id.contains("/") && !id.startsWith("Etc/")));
        if (!accepted) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "时区须为地区名（如 Asia/Shanghai）或 UTC: " + tz.strip(),
                    "INVALID_TIMEZONE");
        }
        return zone;
    }
}
