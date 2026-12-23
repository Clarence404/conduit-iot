package dev.conduit.server.product;

import dev.conduit.server.device.DeviceStats.ProductCounts;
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
     */
    public record SaveProductRequest(@NotBlank(message = "{validation.notBlank}") @Size(max = 128, message = "{validation.length128}") String name, @Size(max = 512, message = "{validation.length512}") String description,
                                     @Size(max = 32, message = "{validation.length32}") String codec,
                                     @Pattern(regexp = "DIRECT|GATEWAY", message = "{validation.product.nodeType}")
                                     String nodeType) {
    }

    /**
     * 产品响应视图。
     *
     * @param propertyCount 物模型属性数
     * @param nodeType      节点类型 DIRECT / GATEWAY（V0.4-D）
     * @param deviceCount   产品下的设备数
     * @param onlineCount   产品下的在线设备数；Redis 不可用时为 null
     */
    public record ProductView(String productKey, String name, String description, String codec, String nodeType,
                              int propertyCount, int deviceCount, Integer onlineCount, OffsetDateTime createdAt) {

        /** 由实体、属性数与设备计数组装视图。 */
        static ProductView of(Product p, int propertyCount, ProductCounts counts) {
            return new ProductView(p.getProductKey(), p.getName(), p.getDescription(), p.getCodec(), p.getNodeType(), propertyCount,
                    counts.deviceCount(), counts.onlineCount(), p.getCreatedAt());
        }
    }
}
