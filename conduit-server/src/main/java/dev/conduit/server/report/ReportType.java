package dev.conduit.server.report;

/** 报表类型（V0.6-C spec 3）。写与下载除 {@code report.*} 权限外，还要求类型对应的数据权限。 */
public enum ReportType {
    /** 告警汇总。 */
    ALARM_SUMMARY("alarm.read", "告警汇总"),
    /** 设备状态。 */
    DEVICE_STATUS("device.read", "设备状态"),
    /** 遥测。 */
    TELEMETRY("telemetry.history.read", "遥测");

    private final String dataPermission;
    private final String label;

    ReportType(String dataPermission, String label) {
        this.dataPermission = dataPermission;
        this.label = label;
    }

    /** 读取该类报表数据所需的权限码。 */
    public String dataPermission() {
        return dataPermission;
    }

    /** 中文名称。 */
    public String label() {
        return label;
    }
}
