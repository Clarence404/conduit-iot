package dev.conduit.server.collector;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.util.List;

/** OPC UA 采集接口的请求与响应对象（V1.1-C）。 */
public final class OpcUaDtos {

    private OpcUaDtos() {
    }

    /**
     * 点表的一行。
     *
     * @param property 测点标识，须在物模型中且不是计算字段
     * @param node     节点，如 {@code ns=3;s=Pump.Temp} 或 {@code nsu=…;s=…}；可含占位符 {@code {id}}，读取时换成设备自己的标识
     * @param scale    倍率，缺省 1；只对数值有意义
     * @param offset   偏移，缺省 0
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record NodeSpec(String property, String node, BigDecimal scale, BigDecimal offset) {
    }

    /** 整份替换产品的点表。 */
    public record NodesRequest(@NotNull(message = "{validation.notNull}") List<NodeSpec> points) {
    }

    /** 产品的点表。 */
    public record NodesView(List<NodeSpec> points) {
    }

    /**
     * 一个连接。
     *
     * @param name        名称，同一网关内唯一
     * @param url         {@code opc.tcp://地址[:端口][/路径]}，端口缺省 4840
     * @param security    NONE / SIGN / SIGN_AND_ENCRYPT（缺省）
     * @param account     采集程序配置文件里的账号名称；空为匿名。不加密时不能用
     * @param fingerprint 信任的服务器证书的 SHA-256 指纹；没有信任时不会读取
     */
    public record ServerSpec(String name, String url, String security, String account, String fingerprint) {
    }

    /**
     * 连接与它的运行情况。
     *
     * @param deviceCount 用这个连接的设备数（只数调用者看得到的）
     * @param connected   采集程序现在是否连着；没有设备在用或还没有报告时为 null
     * @param error       连不上的原因码
     * @param detail      原因的细节，如 OPC UA 状态码名称
     * @param serverCertificate 服务器换了证书时，新证书的情况
     */
    public record ServerView(Long id, String name, String url, String security, String account, String fingerprint,
                             long deviceCount, Boolean connected, String error, String detail, JsonNode serverCertificate) {
    }

    /** 可以用来浏览选点的连接。 */
    public record ServerOption(Long id, String name, String gatewayKey, String gatewayName) {
    }

    /**
     * 一台设备的采集设置。
     *
     * @param serverId        用哪个连接
     * @param nodeKey         替换点表中占位符 {@code {id}} 的内容
     * @param intervalSeconds 多久读一次，缺省 60
     */
    public record OpcUaAddressSpec(Long serverId, String nodeKey, Integer intervalSeconds) {
    }

    /** 设置一台设备；address 为 null 表示不再采集。 */
    public record OpcUaDeviceAddress(String deviceKey, OpcUaAddressSpec address) {
    }

    /** 批量设置；没有列出的设备不变。 */
    public record OpcUaAddressesRequest(@NotNull(message = "{validation.notNull}") List<OpcUaDeviceAddress> devices) {
    }

    /**
     * 浏览一层。
     *
     * @param node   从哪个节点开始，空为最上层
     * @param offset 跳过前多少个，用于「加载更多」
     */
    public record BrowseRequest(Long serverId, String node, Integer offset) {
    }

    /** 试读：不给设置或测点时用已保存的。 */
    public record OpcUaReadRequest(String deviceKey, OpcUaAddressSpec address, List<NodeSpec> points) {
    }

    /**
     * 试连、浏览或试读的结果。内容由现场程序给出，只用于显示。
     *
     * @param done                 采集程序是否已回复
     * @param error                整个请求失败的原因码
     * @param detail               原因的细节
     * @param serverName           服务器自报的名称
     * @param serverCertificate    服务器的证书：subject、notBefore、notAfter、fingerprint
     * @param collectorCertificate 采集程序自己的证书，供在服务器上核对
     * @param nodes                浏览到的节点：node、name、variable、children、type、raw、quality、sourceTime
     * @param more                 这一层还有没列出的
     * @param points               试读的每个测点：property、node、raw、value、type、quality、sourceTime，或 error
     */
    public record ResultView(String id, boolean done, String error, String detail, String serverName,
                             JsonNode serverCertificate, JsonNode collectorCertificate, JsonNode nodes, boolean more,
                             JsonNode points) {
    }
}
