package dev.conduit.collector.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.util.List;

/**
 * 配置里的 OPC UA 部分（V1.1-C）：连接、各产品的点表、各设备用哪个连接。
 *
 * @param servers  要连的服务器
 * @param products 用到的产品及其点表
 * @param devices  要采集的设备
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OpcUaConfig(List<Server> servers, List<Product> products, List<Device> devices) {

    public static final OpcUaConfig EMPTY = new OpcUaConfig(List.of(), List.of(), List.of());

    public OpcUaConfig {
        servers = servers == null ? List.of() : List.copyOf(servers);
        products = products == null ? List.of() : List.copyOf(products);
        devices = devices == null ? List.of() : List.copyOf(devices);
    }

    /**
     * 一个服务器。两个相同的描述可以共用一条连接。
     *
     * @param id          平台上的编号；试连还没保存的连接时为 0
     * @param url         {@code opc.tcp://host:port[/path]}
     * @param security    加密方式
     * @param account     现场配置文件里的账号名称，空为匿名
     * @param fingerprint 已信任的服务器证书的 SHA-256 指纹（小写十六进制），还没信任时为空
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Server(long id, String url, Security security, String account, String fingerprint) {
    }

    /** 加密方式。 */
    public enum Security {
        NONE, SIGN, SIGN_AND_ENCRYPT
    }

    /** 一个产品的点表。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Product(String productKey, String codec, List<Node> points) {

        public Product {
            points = points == null ? List.of() : List.copyOf(points);
        }
    }

    /**
     * 点表的一行。
     *
     * @param property     测点标识
     * @param propertyType 测点在物模型中的类型
     * @param node         节点，{@code ns=3;s=…} 或 {@code nsu=…;s=…}，可含占位符 {@value #PLACEHOLDER}
     * @param scale        倍率，空为 1
     * @param offset       偏移，空为 0
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Node(String property, String propertyType, String node, BigDecimal scale, BigDecimal offset) {

        /** 读取时换成设备自己的标识，同型号设备因此共用一份点表。 */
        public static final String PLACEHOLDER = "{id}";

        /** 换掉占位符后的节点。 */
        public String nodeOf(String nodeKey) {
            return node.replace(PLACEHOLDER, nodeKey == null ? "" : nodeKey);
        }
    }

    /**
     * 一台设备。
     *
     * @param server  所用连接的编号
     * @param nodeKey 替换占位符的内容，没有占位符时为空
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Device(String deviceKey, String productKey, long server, String nodeKey, int intervalSeconds) {
    }
}
