package dev.conduit.server.telemetry;

import java.util.List;

/**
 * 多设备最新值接口 {@code POST /api/v1/telemetry/latest/batch} 的请求与响应（V0.6-A spec 4.1）。
 * 请求体经 {@code BatchRequestReader} 严格读取：顶层与条目中出现未声明的字段 400 {@code UNKNOWN_FIELD}。
 */
public final class LatestBatchDtos {

    private LatestBatchDtos() {
    }

    /**
     * 请求：1～200 个条目。
     *
     * @param items 每个条目一台设备及要读的属性；同一 deviceKey 重复出现时合并属性
     */
    public record LatestBatchRequest(List<Item> items) {
    }

    /**
     * 请求条目。
     *
     * @param deviceKey  设备 Key
     * @param properties 1～16 个属性标识（格式同物模型标识）
     */
    public record Item(String deviceKey, List<String> properties) {
    }

    /**
     * 响应。
     *
     * @param items   调用者可见的设备，按请求中首次出现的顺序
     * @param missing 查不到的设备 Key（不存在、其他租户、无权一律在此，不区分），按请求顺序、去重
     */
    public record LatestBatchView(List<DeviceLatest> items, List<String> missing) {
    }

    /**
     * 一台设备的最新值。
     *
     * @param deviceKey  设备 Key
     * @param deviceName 设备名称
     * @param online     是否在线（没有在线状态记录为 false）
     * @param values     请求的属性，按请求中的顺序（合并后去重）
     */
    public record DeviceLatest(String deviceKey, String deviceName, boolean online, List<ValueView> values) {
    }

    /**
     * 一个属性的最新值与物模型元数据。无样本的值为 null（未上报，不补 0）；
     * 物模型之外的属性返回 Redis 中的原始值，其元数据（单位、小数位、类型等）为 null。
     *
     * @param identifier 属性标识
     * @param name       物模型中的名称；模型外的属性为标识本身
     * @param value      最新值；无样本为 null；模型外的属性为 Redis 原始值
     * @param ts         最新值的设备时间戳（毫秒）；无样本为 null
     * @param unit       单位；模型外或未定义为 null
     * @param decimals   小数位；同上
     * @param type       数据类型（DOUBLE / INT / BOOL / TEXT / ENUM）；模型外为 null
     * @param enumLabel  枚举值的文字；仅 ENUM 且值有定义时非 null（与单台最新值接口一致）
     */
    public record ValueView(String identifier, String name, Object value, Long ts, String unit, Integer decimals,
                            String type, String enumLabel) {
    }
}
