package dev.conduit.server.shadow;

import dev.conduit.server.web.StoredTextSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.EnumItem;

import java.time.Instant;
import java.util.List;

/**
 * 设备影子接口（V0.4-A2 spec 6.1）的请求体、响应体与状态枚举。界面（conduit-ui 影子标签）按本文件的字段取值。
 * <p>时间字段：{@code Instant} 序列化为 ISO-8601 字符串；名称以 {@code At} / {@code Ts} 结尾且类型为 {@code long} /
 * {@code Long} 的是毫秒时间戳。
 */
public final class ShadowDtos {

    private ShadowDtos() {
    }

    /** 单个期望属性的同步状态（spec 5.3，自上而下取第一个满足的）。 */
    public enum ShadowPropertyState {
        /** 属性已不可写：物模型中该属性已删除或改为只读；不再下发，可清除。 */
        NOT_WRITABLE,
        /** 设备拒绝：该属性的这次修改落在被设备拒绝、且尚未被任何确认覆盖的文档里。 */
        REJECTED,
        /** 已同步：设备已确认包含这次修改的版本，且最新上报值等于期望值。 */
        SYNCED,
        /** 待同步：其余情况，原因见 {@link ShadowPendingReason}。 */
        PENDING
    }

    /** 待同步的原因；整台设备取最靠前的一条（设备离线 → 等待设备确认 → 上报值与期望不符）。 */
    public enum ShadowPendingReason {
        /** 设备未确认这次修改，且当前离线（上线后自动下发）。 */
        DEVICE_OFFLINE,
        /** 设备在线，已下发或即将下发，等待设备确认。 */
        AWAITING_ACK,
        /** 设备已确认，但最新上报值与期望值不等（含尚未上报该属性）。 */
        VALUE_MISMATCH
    }

    /** 整台设备的影子状态。 */
    public enum ShadowStatus {
        /** 全部（可写的）期望属性已同步。 */
        SYNCED,
        /** 至少一个属性待同步，原因见视图的 {@code reason}。 */
        PENDING,
        /** 至少一个属性被设备拒绝（优先于待同步）。 */
        REJECTED,
        /** 没有需要同步的期望值（无期望值，或只剩已不可写的属性）。 */
        EMPTY
    }

    /** 修改期望值 / 重新下发之后的下发结果；GET 时为 null。 */
    public enum ShadowDispatch {
        /** 已写入下行流（设备在线）。 */
        SENT,
        /** 设备离线，只保存；上线后自动下发。 */
        DEVICE_OFFLINE,
        /** 写下行流失败（结果未知），重发清扫会补发；接口仍返回 200。 */
        RETRY_PENDING,
        /** 修改与当前期望值完全相同，未产生新版本、未下发。 */
        UNCHANGED,
        /** 已被并发的另一次修改取代（版本已变），由那次修改负责下发。 */
        SUPERSEDED
    }

    /**
     * 批量任务修改一台设备期望值的结果（V0.4-A3），供执行器决定跟踪方式。
     *
     * @param version  修改后的影子版本；内容不变（{@link ShadowDispatch#UNCHANGED}）时为当前版本，无影子行时为 0。
     *                 设备确认版本 ≥ 该值即视为本次写入已生效
     * @param online   写入时设备是否在线；离线的设备由执行器记为「等上线」，不占在途名额
     * @param dispatch 下发结果
     */
    public record ShadowBatchOutcome(long version, boolean online, ShadowDispatch dispatch) {
    }

    /**
     * 修改期望值的请求。
     *
     * @param desired         属性标识 → 新期望值；值为 JSON null 表示清除该属性的期望值。1～32 个属性
     * @param expectedVersion 可选；给出且不等于当前版本时 409 {@code SHADOW_VERSION_CONFLICT}
     */
    public record PatchDesiredRequest(JsonNode desired, Long expectedVersion) {
    }

    /**
     * 属性的物模型定义（界面据此生成输入控件、显示单位与枚举标签）。
     *
     * @param id        属性标识
     * @param name      显示名称
     * @param type      数据类型
     * @param unit      单位，可空
     * @param min       下限，可空
     * @param max       上限，可空
     * @param decimals  小数位（DOUBLE），可空
     * @param enumItems 枚举项（ENUM），其他类型为空列表
     */
    public record PropertyDef(String id, String name, DataType type, String unit, Double min, Double max,
                              Integer decimals, List<EnumItem> enumItems) {
    }

    /**
     * 设备最近一次拒绝（spec 4.2）。
     *
     * @param version  被拒绝的文档版本
     * @param code     设备给出的非 0 错误码
     * @param message  设备给出的原因，可空
     * @param property 导致拒绝的属性标识，可空；界面把原因显示在该行，其余被牵连的行提示「同批修改被设备拒绝」
     * @param at       平台收到拒绝的时间
     */
    public record Rejection(long version, int code, String message, String property, Instant at) {
    }

    /**
     * 一个期望属性的行。
     *
     * @param id             属性标识
     * @param name           显示名称；属性已从物模型删除时为 null
     * @param type           数据类型；属性已删除时为 null
     * @param unit           单位，可空
     * @param min            下限，可空
     * @param max            上限，可空
     * @param decimals       小数位，可空
     * @param enumItems      枚举项（ENUM），其他类型或属性已删除时为空列表
     * @param writable       属性当前是否可写（已删除为 false）；不可写的只能清除
     * @param desired        期望值（JSON 值，按类型：数值 / 布尔 / 文本）
     * @param desiredVersion 最近一次修改该属性时的文档版本
     * @param updatedAt      最近一次修改该属性的时间（毫秒）
     * @param updatedBy      修改人用户名快照
     * @param reported       最新上报值；没有读最新值权限或尚未上报时为 null
     * @param reportedTs     最新上报值的设备时间（毫秒）；同上为 null
     * @param state          同步状态；没有读最新值权限时为 null
     * @param reason         {@code state} 为 PENDING 时的原因，否则为 null
     */
    public record PropertyRow(String id, String name, DataType type, String unit, Double min, Double max,
                              Integer decimals, List<EnumItem> enumItems, boolean writable, JsonNode desired,
                              long desiredVersion, long updatedAt,
                              @JsonSerialize(using = StoredTextSerializer.class) String updatedBy, Object reported, Long reportedTs,
                              ShadowPropertyState state, ShadowPendingReason reason) {
    }

    /**
     * 设备影子视图（GET 与修改 / 重新下发的响应）。设备从未设过期望值时 {@code version = 0}、{@code properties} 为空。
     *
     * @param version          期望值文档的当前版本（0 表示从未设置）
     * @param ackedVersion     设备最近确认（code = 0）的版本，初始 0
     * @param ackedAt          最近确认时间，可空
     * @param rejection        最近一次尚未被更高确认清除的拒绝，可空
     * @param lastSentVersion  最近一次下发的版本，可空
     * @param lastSentAt       最近一次下发时间，可空
     * @param sendAttempts     同一版本已下发次数（界面显示「第 n 次」）
     * @param online           设备当前是否在线
     * @param reportedVisible  当前用户是否有读最新值权限；false 时各行的上报值、状态与整台设备状态都为 null
     * @param status           整台设备状态；{@code reportedVisible} 为 false 时为 null
     * @param reason           {@code status} 为 PENDING 时最靠前的原因，否则为 null
     * @param properties       期望属性行，按物模型属性顺序，已删除的属性排在最后
     * @param available        可写但尚未设置期望值的属性（供「设置期望值」选择）
     * @param dispatch         修改 / 重新下发的下发结果；GET 为 null
     */
    public record ShadowView(long version, long ackedVersion, Instant ackedAt, Rejection rejection,
                             Long lastSentVersion, Instant lastSentAt, int sendAttempts, boolean online,
                             boolean reportedVisible, ShadowStatus status, ShadowPendingReason reason,
                             List<PropertyRow> properties, List<PropertyDef> available, ShadowDispatch dispatch) {

        /** 返回只替换下发结果的副本。 */
        public ShadowView withDispatch(ShadowDispatch value) {
            return new ShadowView(version, ackedVersion, ackedAt, rejection, lastSentVersion, lastSentAt,
                    sendAttempts, online, reportedVisible, status, reason, properties, available, value);
        }
    }
}
