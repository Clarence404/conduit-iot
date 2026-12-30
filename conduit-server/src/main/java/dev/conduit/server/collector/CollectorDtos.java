package dev.conduit.server.collector;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.util.List;

/** Modbus 采集接口的请求与响应对象（V1.1-B）。 */
public final class CollectorDtos {

    private CollectorDtos() {
    }

    /**
     * 点表的一行。
     *
     * @param property  测点标识，须在物模型中、不是文本也不是计算字段
     * @param area      COIL / DISCRETE_INPUT / HOLDING_REGISTER / INPUT_REGISTER
     * @param address   从 0 开始的地址
     * @param dataType  INT16 / UINT16 / BIT / INT32 / UINT32 / FLOAT32 / INT64 / UINT64 / FLOAT64；线圈与离散输入不填
     * @param byteOrder ABCD（缺省）/ CDAB / BADC / DCBA
     * @param bit       dataType 为 BIT 时取第几位，0～15，0 为最低位
     * @param scale     倍率，缺省 1
     * @param offset    偏移，缺省 0
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PointSpec(String property, String area, Integer address, String dataType, String byteOrder, Integer bit,
                            BigDecimal scale, BigDecimal offset) {
    }

    /** 整份替换产品的点表。 */
    public record PointsRequest(@NotNull(message = "{validation.notNull}") List<PointSpec> points) {
    }

    /** 产品的点表。 */
    public record PointsView(List<PointSpec> points) {
    }

    /**
     * 一台设备的地址。
     *
     * @param framing         TCP（缺省）/ RTU_OVER_TCP（串口服务器透传）
     * @param unitId          站号，缺省 1
     * @param intervalSeconds 多久读一次，缺省 60
     */
    public record AddressSpec(String host, Integer port, String framing, Integer unitId, Integer intervalSeconds) {
    }

    /** 设置一台设备的地址；address 为 null 表示不再采集。 */
    public record DeviceAddress(String deviceKey, AddressSpec address) {
    }

    /** 批量设置地址；没有列出的设备不变。 */
    public record AddressesRequest(@NotNull(message = "{validation.notNull}") List<DeviceAddress> devices) {
    }

    /**
     * 采集情况。
     *
     * @param version         平台当前配置的版本
     * @param reportedVersion 采集程序正在用的版本；null 为从没连上来过
     * @param reportedAt      采集程序最近一次报告的时刻（毫秒）
     * @param pendingBytes    现场还没发上来的数据量
     * @param droppedBytes    现场因存满丢掉的数据量
     * @param tooLarge        配置过大，发不下去：须减少测点或拆成多个网关
     * @param program         采集程序的版本；V1.1-C 之前的程序不报，为 null
     * @param features        采集程序支持的采集方式（modbus、opcua）
     * @param opcuaServers    网关的 OPC UA 连接
     */
    public record CollectorView(String version, String reportedVersion, Long reportedAt, Long pendingBytes,
                                Long droppedBytes, boolean tooLarge, List<CollectedDevice> devices, String program,
                                List<String> features, List<OpcUaDtos.ServerView> opcuaServers) {
    }

    /**
     * 一台子设备的采集情况。
     *
     * @param address   没有配地址为 null
     * @param method    所属产品的采集方式：MODBUS / OPCUA；还没有点表为 null
     * @param pointCount 所属产品点表的行数；0 时即使配了地址也不采集
     * @param lastAt    最近一次读取的时刻；没有读过为 null
     * @param lastOkAt  最近一次读到数据的时刻
     * @param error     最近一次失败的原因码，成功为 null
     * @param badPoints 读不了的测点
     * @param pointErrors 读不了的测点 → 原因码；旧采集程序不报原因，为空
     * @param opcua     OPC UA 的设置；没有为 null，与 address 至多一个有值
     */
    public record CollectedDevice(String deviceKey, String name, String productKey, String productName, String status,
                                  AddressSpec address, String method, int pointCount, Long lastAt, Long lastOkAt, String error,
                                  List<String> badPoints, java.util.Map<String, String> pointErrors,
                                  OpcUaDtos.OpcUaAddressSpec opcua) {
    }

    /** 试读：不给地址或测点时用已保存的。 */
    public record TestReadRequest(String deviceKey, AddressSpec address, List<PointSpec> points) {
    }

    /** 已发出的试读。 */
    public record TestReadStarted(String id) {
    }

    /**
     * 试读结果。
     *
     * @param done   采集程序是否已回复
     * @param points 每个测点的 hex（原始字节）、raw（原始值）、value（换算后的值），或 error（原因码）
     */
    public record TestReadView(String id, boolean done, JsonNode points) {
    }
}
