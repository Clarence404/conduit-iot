package dev.conduit.server.device;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 设备导出的一行明细（V0.6-B spec 4.2），由 {@link DeviceMapper#selectExportRows} 一次带 join 的查询取得。
 * 关联对象（产品、项目、站点、资产、网关）不在调用者授权范围内时对应列为 null；{@code gatewayDeviceId} 非空即经网关接入。
 */
@Data
public class DeviceExportRow {
    private Long id;
    private String deviceKey;
    private String name;
    private String status;
    private String firmwareVersion;
    private OffsetDateTime createdAt;
    private Long gatewayDeviceId;
    private String productName;
    private String productKey;
    private String projectName;
    private String siteName;
    private String assetName;
    private String gatewayKey;
}
