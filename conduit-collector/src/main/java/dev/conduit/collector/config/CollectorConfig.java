package dev.conduit.collector.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * 平台下发的采集配置（V1.1-B）：版本、各产品的点表、各设备的地址。未知字段忽略，平台先升级时旧程序照常工作。
 *
 * @param version  内容的摘要，平台与采集程序据此判断是否一致
 * @param products 用到的产品及其点表
 * @param devices  要采集的设备
 * @param opcua    OPC UA 部分（V1.1-C），平台没有配置时为空
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CollectorConfig(String version, List<Product> products, List<Device> devices,
                              OpcUaConfig opcua) {

    /** 还没有取到配置。 */
    public static final CollectorConfig EMPTY = new CollectorConfig(null, List.of(), List.of(),
            OpcUaConfig.EMPTY);

    public CollectorConfig {
        products = products == null ? List.of() : List.copyOf(products);
        devices = devices == null ? List.of() : List.copyOf(devices);
        opcua = opcua == null ? OpcUaConfig.EMPTY : opcua;
    }

    /**
     * 一个产品的点表。
     *
     * @param codec 上报格式：standard-json 或 flat-json
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Product(String productKey, String codec, List<Point> points) {

        public Product {
            points = points == null ? List.of() : List.copyOf(points);
        }
    }

    /**
     * 一台设备的地址。
     *
     * @param framing         TCP，或 RTU_OVER_TCP（串口服务器透传）
     * @param unitId          站号
     * @param intervalSeconds 多久读一次
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Device(String deviceKey, String productKey, String host, int port, Framing framing, int unitId,
                         int intervalSeconds) {
    }

    /** 报文格式。 */
    public enum Framing {
        /** 标准 Modbus TCP。 */
        TCP,
        /** 串口服务器把 RTU 报文原样透传到网口。 */
        RTU_OVER_TCP
    }
}
