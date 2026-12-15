package dev.conduit.server.device.imports;

import java.util.List;

/** 设备批量导入接口的响应对象集合。 */
public final class DeviceImportDtos {

    private DeviceImportDtos() {
    }

    /**
     * 行错误。
     *
     * @param row     文件行号（表头为第 1 行）
     * @param column  出错的列名（name / siteCode / assetCode / deviceKey / gatewayKey）
     * @param message 中文说明
     */
    public record RowError(int row, String column, String message) {
    }

    /**
     * 预览的一行解析结果。deviceKey 为空表示将由平台生成。
     */
    public record PreviewRow(int row, String name, String siteCode, String assetCode, String deviceKey,
                             String gatewayKey) {
    }

    /**
     * 预览（dryRun）结果。
     *
     * @param total   数据行总数
     * @param valid   没有任何错误的行数
     * @param errors  全部行错误
     * @param preview 前 20 行解析结果
     */
    public record ImportPreview(int total, int valid, List<RowError> errors, List<PreviewRow> preview) {
    }

    /**
     * 提交时创建的一台设备；deviceSecret 为明文密钥，只在提交响应中出现这一次。
     */
    public record CreatedDevice(String deviceKey, String name, String siteCode, String assetCode,
                                String deviceSecret) {
    }

    /** 提交结果（201）。 */
    public record ImportResult(int created, List<CreatedDevice> devices) {
    }
}
