package dev.conduit.server.product;

import dev.conduit.server.device.DeviceStats.ProductCounts;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;

/**
 * 产品接口的请求与响应对象集合。
 */
public final class ProductDtos {

    private ProductDtos() {
    }

    /**
     * codec 可选：新建时缺省为 standard-json，修改时缺省保持不变。
     * nodeType 可选（V0.4-D）：DIRECT（缺省）或 GATEWAY；新建时缺省 DIRECT，修改时缺省保持不变，
     * 产品下已有设备时不能改变（409 NODE_TYPE_LOCKED）。
     * httpOfflineMinutes 可选（V1.1-A）：用 HTTP 上报的设备多久没有上报算离线，新建时缺省 10，修改时缺省保持不变。
     * protocol 可选（V1.1-D）：接入协议，新建时缺省 MQTT，修改时缺省保持不变；网关只能是 MQTT。
     */
    public record SaveProductRequest(@NotBlank(message = "{validation.notBlank}") @Size(max = 128, message = "{validation.length128}") String name, @Size(max = 512, message = "{validation.length512}") String description,
                                     @Size(max = 32, message = "{validation.length32}") String codec,
                                     @Pattern(regexp = "DIRECT|GATEWAY", message = "{validation.product.nodeType}")
                                     String nodeType,
                                     @Min(value = 1, message = "{validation.product.httpOfflineMinutes}")
                                     @Max(value = 1440, message = "{validation.product.httpOfflineMinutes}")
                                     Integer httpOfflineMinutes,
                                     @Pattern(regexp = AccessProtocol.SELECTABLE, message = "{validation.product.protocol}")
                                     String protocol) {

        /** 不改接入协议。 */
        public SaveProductRequest(String name, String description, String codec, String nodeType, Integer httpOfflineMinutes) {
            this(name, description, codec, nodeType, httpOfflineMinutes, null);
        }

        /** 不改 HTTP 离线时长。 */
        public SaveProductRequest(String name, String description, String codec, String nodeType) {
            this(name, description, codec, nodeType, null, null);
        }
    }

    /**
     * 产品响应视图。
     *
     * @param propertyCount 物模型属性数
     * @param nodeType      节点类型 DIRECT / GATEWAY（V0.4-D）
     * @param protocol      接入协议 MQTT / HTTP / COAP / LWM2M / MODBUS / OPCUA（V1.1-D）
     * @param httpOfflineMinutes 用 HTTP 上报的设备多久没有上报算离线（分钟）
     * @param deviceCount   产品下的设备数
     * @param onlineCount   产品下的在线设备数；Redis 不可用时为 null
     */
    public record ProductView(String productKey, String name, String description, String codec, String nodeType,
                              String protocol, Integer httpOfflineMinutes, int propertyCount, int deviceCount, Integer onlineCount, OffsetDateTime createdAt) {

        /** 由实体、属性数与设备计数组装视图。 */
        static ProductView of(Product p, int propertyCount, ProductCounts counts) {
            return new ProductView(p.getProductKey(), p.getName(), p.getDescription(), p.getCodec(), p.getNodeType(),
                    p.getProtocol(), p.getHttpOfflineMinutes(), propertyCount,
                    counts.deviceCount(), counts.onlineCount(), p.getCreatedAt());
        }
    }
}
