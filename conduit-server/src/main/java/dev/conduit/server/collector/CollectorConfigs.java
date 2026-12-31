package dev.conduit.server.collector;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.thingmodel.ProductProperty;
import dev.conduit.server.thingmodel.ProductPropertyMapper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 拼出发给采集程序的配置（V1.1-B）。版本是内容的摘要，不另外存：点表、地址、绑定、停用、改物模型……
 * 任何一处变了版本自然就变，不会漏。必须在网关所属租户的上下文中调用，不受操作人的数据范围限制。
 */
@Component
public class CollectorConfigs {

    /** EMQX 单条报文缺省上限 1 MB，留出余量。 */
    static final int MAX_BYTES = 900 * 1024;

    private final DeviceMapper devices;
    private final ProductMapper products;
    private final ProductPropertyMapper properties;
    private final ModbusPointMapper points;
    private final ModbusAddressMapper addresses;
    private final OpcUaServerMapper opcuaServers;
    private final OpcUaPointMapper opcuaPoints;
    private final OpcUaAddressMapper opcuaAddresses;
    private final ObjectMapper json;

    public CollectorConfigs(DeviceMapper devices, ProductMapper products, ProductPropertyMapper properties,
                            ModbusPointMapper points, ModbusAddressMapper addresses, OpcUaServerMapper opcuaServers,
                            OpcUaPointMapper opcuaPoints, OpcUaAddressMapper opcuaAddresses, ObjectMapper json) {
        this.devices = devices;
        this.products = products;
        this.properties = properties;
        this.points = points;
        this.addresses = addresses;
        this.opcuaServers = opcuaServers;
        this.opcuaPoints = opcuaPoints;
        this.opcuaAddresses = opcuaAddresses;
        this.json = json;
    }

    /**
     * 一份配置。
     *
     * @param payload 发给采集程序的报文
     */
    public record Config(String version, String payload) {

        public boolean tooLarge() {
            return payload.length() > MAX_BYTES;
        }
    }

    /** 拼出某个网关的配置：绑定在它下面、启用、配了地址的设备，以及它们产品的点表。 */
    public Config of(long gatewayId) {
        return AuthorizationContext.unscoped(() -> build(gatewayId));
    }

    private Config build(long gatewayId) {
        List<Device> children = devices.selectList(new LambdaQueryWrapper<Device>()
                .select(Device::getId, Device::getDeviceKey, Device::getProductId)
                .eq(Device::getGatewayDeviceId, gatewayId).eq(Device::getStatus, Device.ENABLED)
                .orderByAsc(Device::getDeviceKey));
        Map<Long, ModbusAddress> byDevice = children.isEmpty() ? Map.of()
                : addresses.selectBatchIds(children.stream().map(Device::getId).toList()).stream()
                .collect(Collectors.toMap(ModbusAddress::getDeviceId, a -> a));
        List<Device> collected = children.stream().filter(d -> byDevice.containsKey(d.getId())).toList();
        List<Long> productIds = collected.stream().map(Device::getProductId).distinct().sorted().toList();
        ObjectNode doc = json.createObjectNode().put("method", "config");
        Map<Long, Product> byId = new HashMap<>();
        ArrayNode productNodes = doc.putArray("products");
        if (!productIds.isEmpty()) {
            products.selectBatchIds(productIds).forEach(p -> byId.put(p.getId(), p));
            Map<Long, List<ModbusPoint>> pointsOf = points.selectList(new LambdaQueryWrapper<ModbusPoint>()
                            .in(ModbusPoint::getProductId, productIds).orderByAsc(ModbusPoint::getId)).stream()
                    .collect(Collectors.groupingBy(ModbusPoint::getProductId));
            Map<Long, Map<String, String>> types = types(productIds);
            for (Long id : productIds) {
                Product product = byId.get(id);
                ObjectNode n = productNodes.addObject().put("productKey", product.getProductKey())
                        .put("codec", product.getCodec());
                ArrayNode list = n.putArray("points");
                pointsOf.getOrDefault(id, List.of())
                        .forEach(p -> list.add(point(p, types.getOrDefault(id, Map.of()).get(p.getProperty()))));
            }
        }
        ArrayNode deviceNodes = doc.putArray("devices");
        for (Device d : collected) {
            ModbusAddress a = byDevice.get(d.getId());
            address(deviceNodes.addObject().put("deviceKey", d.getDeviceKey())
                    .put("productKey", byId.get(d.getProductId()).getProductKey()), a);
        }
        opcua(doc, gatewayId, children);
        String version = digest(text(doc));
        doc.put("version", version);
        return new Config(version, text(doc));
    }

    /** 产品 → 测点 → 类型。 */
    private Map<Long, Map<String, String>> types(List<Long> productIds) {
        Map<Long, Map<String, String>> types = new HashMap<>();
        properties.selectList(new LambdaQueryWrapper<ProductProperty>().in(ProductProperty::getProductId, productIds))
                .forEach(p -> types.computeIfAbsent(p.getProductId(), k -> new HashMap<>())
                        .put(p.getIdentifier(), p.getDataType().name()));
        return types;
    }

    /** OPC UA 部分（V1.1-C）：没有设备在用时整段不写，旧采集程序的配置版本因此不变。 */
    private void opcua(ObjectNode doc, long gatewayId, List<Device> children) {
        Map<Long, OpcUaServer> servers = opcuaServers.selectList(new LambdaQueryWrapper<OpcUaServer>()
                        .eq(OpcUaServer::getGatewayDeviceId, gatewayId).orderByAsc(OpcUaServer::getId)).stream()
                .collect(Collectors.toMap(OpcUaServer::getId, s -> s, (a, b) -> a, LinkedHashMap::new));
        if (servers.isEmpty() || children.isEmpty()) {
            return;
        }
        // 设备改绑过网关时，原来的连接不属于这个网关，当作没有设置
        Map<Long, OpcUaAddress> byDevice = opcuaAddresses.selectBatchIds(children.stream().map(Device::getId).toList())
                .stream().filter(a -> servers.containsKey(a.getServerId()))
                .collect(Collectors.toMap(OpcUaAddress::getDeviceId, a -> a));
        List<Device> collected = children.stream().filter(d -> byDevice.containsKey(d.getId())).toList();
        if (collected.isEmpty()) {
            return;
        }
        ObjectNode root = doc.putObject("opcua");
        ArrayNode serverNodes = root.putArray("servers");
        servers.values().stream().filter(s -> byDevice.values().stream().anyMatch(a -> a.getServerId().equals(s.getId())))
                .forEach(s -> serverNodes.add(server(s)));
        List<Long> productIds = collected.stream().map(Device::getProductId).distinct().sorted().toList();
        Map<Long, Product> byId = products.selectBatchIds(productIds).stream()
                .collect(Collectors.toMap(Product::getId, p -> p));
        Map<Long, List<OpcUaPoint>> pointsOf = opcuaPoints.selectList(new LambdaQueryWrapper<OpcUaPoint>()
                        .in(OpcUaPoint::getProductId, productIds).orderByAsc(OpcUaPoint::getId)).stream()
                .collect(Collectors.groupingBy(OpcUaPoint::getProductId));
        Map<Long, Map<String, String>> types = types(productIds);
        ArrayNode productNodes = root.putArray("products");
        for (Long id : productIds) {
            ArrayNode list = productNodes.addObject().put("productKey", byId.get(id).getProductKey())
                    .put("codec", byId.get(id).getCodec()).putArray("points");
            pointsOf.getOrDefault(id, List.of())
                    .forEach(p -> list.add(point(p, types.getOrDefault(id, Map.of()).get(p.getProperty()))));
        }
        ArrayNode deviceNodes = root.putArray("devices");
        for (Device d : collected) {
            OpcUaAddress a = byDevice.get(d.getId());
            ObjectNode n = deviceNodes.addObject().put("deviceKey", d.getDeviceKey())
                    .put("productKey", byId.get(d.getProductId()).getProductKey()).put("server", a.getServerId());
            if (a.getNodeKey() != null) {
                n.put("nodeKey", a.getNodeKey());
            }
            n.put("intervalSeconds", a.getIntervalSeconds());
        }
    }

    /** 一个连接，写成采集程序读的样子。 */
    ObjectNode server(OpcUaServer s) {
        ObjectNode n = json.createObjectNode().put("id", s.getId()).put("url", s.getUrl()).put("security", s.getSecurity());
        if (s.getAccount() != null) {
            n.put("account", s.getAccount());
        }
        if (s.getFingerprint() != null) {
            n.put("fingerprint", s.getFingerprint());
        }
        return n;
    }

    /** OPC UA 点表的一行。 */
    ObjectNode point(OpcUaPoint p, String propertyType) {
        ObjectNode n = json.createObjectNode().put("property", p.getProperty()).put("propertyType", propertyType)
                .put("node", p.getNode());
        if (p.getScale() != null) {
            n.put("scale", p.getScale().stripTrailingZeros());
        }
        if (p.getOffsetValue() != null) {
            n.put("offset", p.getOffsetValue().stripTrailingZeros());
        }
        return n;
    }

    /** 点表的一行，写成采集程序读的样子；没有值的字段不写。 */
    ObjectNode point(ModbusPoint p, String propertyType) {
        ObjectNode n = json.createObjectNode().put("property", p.getProperty()).put("propertyType", propertyType)
                .put("area", p.getArea()).put("address", p.getAddress());
        if (p.getDataType() != null) {
            n.put("type", p.getDataType());
        }
        if (p.getByteOrder() != null) {
            n.put("byteOrder", p.getByteOrder());
        }
        if (p.getBitIndex() != null) {
            n.put("bit", p.getBitIndex());
        }
        if (p.getScale() != null) {
            n.put("scale", p.getScale().stripTrailingZeros());
        }
        if (p.getOffsetValue() != null) {
            n.put("offset", p.getOffsetValue().stripTrailingZeros());
        }
        return n;
    }

    static ObjectNode address(ObjectNode n, ModbusAddress a) {
        return n.put("host", a.getHost()).put("port", a.getPort()).put("framing", a.getFraming())
                .put("unitId", a.getUnitId()).put("intervalSeconds", a.getIntervalSeconds());
    }

    private String text(ObjectNode doc) {
        try {
            return json.writeValueAsString(doc);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String digest(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
