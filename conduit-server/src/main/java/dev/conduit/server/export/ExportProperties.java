package dev.conduit.server.export;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * CSV 导出配置（前缀 conduit.export，V0.6-B spec 4.1）。任一项非正时启动失败。
 *
 * @param maxConcurrent   每个 server 实例同时进行的导出数上限，满了 429 {@code EXPORT_BUSY}
 * @param maxRows         设备与告警导出的行数上限，超过 400 {@code EXPORT_TOO_LARGE}（不截断）
 * @param maxHistoryRows  单设备历史导出的行数上限（原始与聚合相同）
 */
@ConfigurationProperties("conduit.export")
public record ExportProperties(@DefaultValue("4") int maxConcurrent,
                               @DefaultValue("50000") int maxRows,
                               @DefaultValue("200000") int maxHistoryRows) {

    /** 任一项非正则启动失败。 */
    public ExportProperties {
        if (maxConcurrent <= 0 || maxRows <= 0 || maxHistoryRows <= 0) {
            throw new IllegalArgumentException("conduit.export 的 max-concurrent / max-rows / max-history-rows 必须为正数");
        }
    }
}
