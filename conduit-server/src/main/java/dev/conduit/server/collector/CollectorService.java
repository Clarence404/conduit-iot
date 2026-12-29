package dev.conduit.server.collector;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.collector.CollectorDtos.AddressSpec;
import dev.conduit.server.collector.CollectorDtos.CollectedDevice;
import dev.conduit.server.collector.CollectorDtos.CollectorView;
import dev.conduit.server.collector.CollectorDtos.DeviceAddress;
import dev.conduit.server.collector.CollectorDtos.PointSpec;
import dev.conduit.server.collector.CollectorDtos.TestReadRequest;
import dev.conduit.server.collector.CollectorDtos.TestReadView;
import dev.conduit.server.command.CommandIds;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.product.ProductService;
import dev.conduit.server.thingmodel.ProductProperty;
import dev.conduit.server.thingmodel.ProductPropertyMapper;
import dev.conduit.server.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Modbus 采集的点表、地址、运行情况与试读（V1.1-B）。
 * 修改提交后通知相关的采集程序来取新配置；通知丢了也没关系，采集程序每分钟会自己比对一次版本。
 */
@Service
public class CollectorService {

    private static final Logger log = LoggerFactory.getLogger(CollectorService.class);
    /** 一次试读最多几个测点。 */
    static final int MAX_TEST_POINTS = 50;

    private final DeviceService deviceService;
    private final ProductService productService;
    private final DeviceMapper devices;
    private final ProductMapper products;
    private final ProductPropertyMapper properties;
    private final ModbusPointMapper points;
    private final ModbusAddressMapper addresses;
    private final CollectorConfigs configs;
    private final CollectorDownlink downlink;
    private final CollectorStore store;
    private final PresenceStore presence;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public CollectorService(DeviceService deviceService, ProductService productService, DeviceMapper devices,
                            ProductMapper products, ProductPropertyMapper properties, ModbusPointMapper points,
                            ModbusAddressMapper addresses, CollectorConfigs configs, CollectorDownlink downlink,
                            CollectorStore store, PresenceStore presence, TransactionTemplate tx, ObjectMapper json) {
        this.deviceService = deviceService;
        this.productService = productService;
        this.devices = devices;
        this.products = products;
        this.properties = properties;
        this.points = points;
        this.addresses = addresses;
        this.configs = configs;
        this.downlink = downlink;
        this.store = store;
        this.presence = presence;
        this.tx = tx;
        this.json = json;
    }

    // ---- 点表

    /** 产品的点表，按录入顺序。 */
    public List<PointSpec> points(String productKey) {
        return pointsOf(productService.require(productKey).getId()).stream().map(CollectorService::spec).toList();
    }

    /** 整份替换点表。 */
    public List<PointSpec> replacePoints(String productKey, List<PointSpec> request) {
        Product product = productService.require(productKey);
        List<PointSpec> specs = storePoints(product, request);
        List<Long> gateways = AuthorizationContext.unscoped(() -> devices.selectList(new LambdaQueryWrapper<Device>()
                .select(Device::getGatewayDeviceId).eq(Device::getProductId, product.getId())
                .isNotNull(Device::getGatewayDeviceId).groupBy(Device::getGatewayDeviceId))).stream()
                .map(Device::getGatewayDeviceId).toList();
        if (!gateways.isEmpty()) {
            notifyChanged(AuthorizationContext.unscoped(() -> devices.selectBatchIds(gateways)));
        }
        return specs;
    }

    /**
     * 只存不通知：配置迁移在自己的大事务里调用，提交后采集程序最迟 1 分钟自己发现。文件里没有的测点保留。
     */
    public void mergePoints(String productKey, List<PointSpec> request) {
        Product product = productService.require(productKey);
        java.util.Set<String> given = request.stream().filter(Objects::nonNull).map(PointSpec::property)
                .collect(Collectors.toSet());
        List<PointSpec> all = new ArrayList<>(points(productKey).stream().filter(p -> !given.contains(p.property())).toList());
        all.addAll(request);
        storePoints(product, all);
    }

    private List<PointSpec> storePoints(Product product, List<PointSpec> request) {
        return tx.execute(status -> {
            // 同一产品的修改排队，否则两个人同时保存会混在一起
            products.lockById(product.getId());
            List<PointSpec> checked = ModbusRules.points(request, modelOf(product.getId()));
            points.delete(new LambdaQueryWrapper<ModbusPoint>().eq(ModbusPoint::getProductId, product.getId()));
            checked.forEach(s -> points.insert(entity(product.getId(), s)));
            return checked;
        });
    }

    private List<ModbusPoint> pointsOf(long productId) {
        return points.selectList(new LambdaQueryWrapper<ModbusPoint>().eq(ModbusPoint::getProductId, productId)
                .orderByAsc(ModbusPoint::getId));
    }

    private Map<String, ProductProperty> modelOf(long productId) {
        return properties.selectList(new LambdaQueryWrapper<ProductProperty>().eq(ProductProperty::getProductId, productId))
                .stream().collect(Collectors.toMap(ProductProperty::getIdentifier, Function.identity()));
    }

    private static ModbusPoint entity(long productId, PointSpec s) {
        ModbusPoint p = new ModbusPoint();
        p.setProductId(productId);
        p.setProperty(s.property());
        p.setArea(s.area());
        p.setAddress(s.address());
        p.setDataType(s.dataType());
        p.setByteOrder(s.byteOrder());
        p.setBitIndex(s.bit());
        p.setScale(s.scale());
        p.setOffsetValue(s.offset());
        return p;
    }

    /** 存库的一行转成接口的样子；倍率去掉末尾的 0，免得 0.10 与 0.1 被当成不同。 */
    public static PointSpec spec(ModbusPoint p) {
        return new PointSpec(p.getProperty(), p.getArea(), p.getAddress(), p.getDataType(), p.getByteOrder(),
                p.getBitIndex(), plain(p.getScale()), plain(p.getOffsetValue()));
    }

    private static java.math.BigDecimal plain(java.math.BigDecimal v) {
        return v == null ? null : new java.math.BigDecimal(v.stripTrailingZeros().toPlainString());
    }

    // ---- 地址与运行情况

    /** 网关的采集情况：每台子设备的地址与最近的读取结果。只列调用者看得到的子设备。 */
    public CollectorView view(String gatewayKey) {
        Device gateway = requireGateway(gatewayKey);
        List<Device> children = children(gateway);
        Map<Long, ModbusAddress> byDevice = children.isEmpty() ? Map.of()
                : addresses.selectBatchIds(children.stream().map(Device::getId).toList()).stream()
                .collect(Collectors.toMap(ModbusAddress::getDeviceId, a -> a));
        List<Long> productIds = children.stream().map(Device::getProductId).distinct().toList();
        Map<Long, Product> byProduct = productIds.isEmpty() ? Map.of() : products.selectBatchIds(productIds).stream()
                .collect(Collectors.toMap(Product::getId, p -> p));
        Map<Long, Integer> counts = new HashMap<>();
        if (!productIds.isEmpty()) {
            points.selectList(new LambdaQueryWrapper<ModbusPoint>().select(ModbusPoint::getProductId)
                    .in(ModbusPoint::getProductId, productIds)).forEach(p -> counts.merge(p.getProductId(), 1, Integer::sum));
        }
        JsonNode status = readStatus(gatewayKey);
        Map<String, JsonNode> reported = new HashMap<>();
        status.path("devices").forEach(n -> reported.put(n.path("deviceKey").asText(), n));
        CollectorConfigs.Config config = configs.of(gateway.getId());
        List<CollectedDevice> rows = children.stream().map(d -> {
            JsonNode n = reported.getOrDefault(d.getDeviceKey(), json.createObjectNode());
            ModbusAddress a = byDevice.get(d.getId());
            Product product = byProduct.get(d.getProductId());
            List<String> bad = new ArrayList<>();
            n.path("badPoints").forEach(p -> bad.add(p.asText()));
            return new CollectedDevice(d.getDeviceKey(), d.getName(), product.getProductKey(), product.getName(),
                    d.getStatus(), a == null ? null : new AddressSpec(a.getHost(), a.getPort(), a.getFraming(),
                    a.getUnitId(), a.getIntervalSeconds()), counts.getOrDefault(d.getProductId(), 0),
                    positive(n.path("lastAt")), positive(n.path("lastOkAt")), n.path("error").asText(null), bad);
        }).toList();
        return new CollectorView(config.version(), status.path("version").asText(null), positive(status.path("receivedAt")),
                status.has("pendingBytes") ? status.path("pendingBytes").asLong() : null,
                status.has("droppedBytes") ? status.path("droppedBytes").asLong() : null, config.tooLarge(), rows);
    }

    /** Redis 不可用时当作没有报告：地址配置照样能看能改。 */
    private JsonNode readStatus(String gatewayKey) {
        try {
            return store.status(gatewayKey).orElseGet(json::createObjectNode);
        } catch (DataAccessException e) {
            log.warn("Collector status unavailable: {}", e.toString());
            return json.createObjectNode();
        }
    }

    private static Long positive(JsonNode n) {
        return n.asLong() > 0 ? n.asLong() : null;
    }

    /** 设置或去掉一批子设备的地址，全有或全无。 */
    public void setAddresses(String gatewayKey, List<DeviceAddress> request) {
        Device gateway = requireGateway(gatewayKey);
        Map<String, Device> children = children(gateway).stream()
                .collect(Collectors.toMap(Device::getDeviceKey, Function.identity()));
        Map<Long, ModbusAddress> next = new HashMap<>();
        List<Long> ids = new ArrayList<>();
        for (DeviceAddress item : request) {
            Device d = item == null || item.deviceKey() == null ? null : children.get(item.deviceKey());
            if (d == null) {
                throw ApiException.badRequest("NOT_A_SUB_DEVICE", null, item == null ? "" : Objects.toString(item.deviceKey(), ""));
            }
            ids.add(d.getId());
            next.put(d.getId(), item.address() == null ? null
                    : entity(d.getId(), ModbusRules.address(d.getDeviceKey(), item.address())));
        }
        if (ids.isEmpty()) {
            return;
        }
        tx.executeWithoutResult(status -> {
            // 按设备 id 的先后锁行，两个人同时保存时不会互相卡死，也不会撞主键
            next.keySet().stream().sorted().forEach(devices::lockById);
            addresses.deleteBatchIds(ids);
            next.values().stream().filter(Objects::nonNull).forEach(addresses::insert);
        });
        notifyChanged(List.of(gateway));
    }

    private static ModbusAddress entity(long deviceId, AddressSpec s) {
        ModbusAddress a = new ModbusAddress();
        a.setDeviceId(deviceId);
        a.setHost(s.host());
        a.setPort(s.port());
        a.setFraming(s.framing());
        a.setUnitId(s.unitId());
        a.setIntervalSeconds(s.intervalSeconds());
        return a;
    }

    private void notifyChanged(List<Device> gateways) {
        if (gateways.isEmpty()) {
            return;
        }
        Map<Long, String> productKeys = products.selectBatchIds(gateways.stream().map(Device::getProductId).distinct().toList())
                .stream().collect(Collectors.toMap(Product::getId, Product::getProductKey));
        try {
            gateways.forEach(g -> downlink.changed(productKeys.get(g.getProductId()), g.getDeviceKey()));
        } catch (RuntimeException e) {
            log.warn("Collectors not notified, they will pick up the change within a minute: {}", e.toString());
        }
    }

    // ---- 试读

    /**
     * 让采集程序马上读一次，不保存、不上报。
     *
     * @return 试读 id，用它取结果
     */
    public String testRead(String gatewayKey, TestReadRequest request) {
        Device gateway = requireGateway(gatewayKey);
        Device device = children(gateway).stream().filter(d -> d.getDeviceKey().equals(request.deviceKey())).findFirst()
                .orElseThrow(() -> ApiException.badRequest("NOT_A_SUB_DEVICE", null,
                        Objects.toString(request.deviceKey(), "")));
        ModbusAddress address = request.address() != null
                ? entity(device.getId(), ModbusRules.address(device.getDeviceKey(), request.address()))
                : addresses.selectById(device.getId());
        if (address == null) {
            throw ApiException.badRequest("INVALID_MODBUS_ADDRESS", "host", device.getDeviceKey());
        }
        List<ModbusPoint> list = request.points() == null ? pointsOf(device.getProductId())
                : ModbusRules.points(request.points(), modelOf(device.getProductId())).stream()
                .map(s -> entity(device.getProductId(), s)).toList();
        if (list.isEmpty()) {
            throw ApiException.badRequest("NO_MODBUS_POINTS");
        }
        if (!presence.get(gatewayKey).map(Presence::reachable).orElse(false)) {
            throw ApiException.conflict("DEVICE_OFFLINE", "collector");
        }
        Map<String, ProductProperty> model = modelOf(device.getProductId());
        String id = "t-" + CommandIds.next().substring(CommandIds.PREFIX.length());
        ObjectNode body = json.createObjectNode().put("method", "read").put("id", id);
        CollectorConfigs.address(body.putObject("device"), address);
        ArrayNode nodes = body.putArray("points");
        list.stream().limit(MAX_TEST_POINTS)
                .forEach(p -> nodes.add(configs.point(p, model.get(p.getProperty()).getDataType().name())));
        store.startRead(gatewayKey, id);
        try {
            downlink.send(products.selectById(gateway.getProductId()).getProductKey(), gatewayKey, json.writeValueAsString(body));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return id;
    }

    /** 取试读结果。 */
    public TestReadView testReadResult(String gatewayKey, String id) {
        requireGateway(gatewayKey);
        JsonNode body = store.read(gatewayKey, id).orElseThrow(() -> ApiException.notFound("TEST_READ_NOT_FOUND"));
        return new TestReadView(id, body.has("points"), body.path("points").isArray() ? body.path("points")
                : json.createArrayNode());
    }

    // ---- 公用

    private Device requireGateway(String gatewayKey) {
        Device gateway = deviceService.require(gatewayKey);
        if (!Product.GATEWAY.equals(products.selectById(gateway.getProductId()).getNodeType())) {
            throw ApiException.badRequest("NOT_A_GATEWAY", null, gatewayKey);
        }
        return gateway;
    }

    /** 调用者看得到的子设备，按 Key 排序；退役的不列。 */
    private List<Device> children(Device gateway) {
        return devices.selectList(new LambdaQueryWrapper<Device>().eq(Device::getGatewayDeviceId, gateway.getId())
                .ne(Device::getStatus, Device.RETIRED).orderByAsc(Device::getDeviceKey));
    }
}
