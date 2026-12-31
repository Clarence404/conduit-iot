package dev.conduit.server.collector;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.collector.OpcUaDtos.BrowseRequest;
import dev.conduit.server.collector.OpcUaDtos.NodeSpec;
import dev.conduit.server.collector.OpcUaDtos.OpcUaAddressSpec;
import dev.conduit.server.collector.OpcUaDtos.OpcUaDeviceAddress;
import dev.conduit.server.collector.OpcUaDtos.OpcUaReadRequest;
import dev.conduit.server.collector.OpcUaDtos.ResultView;
import dev.conduit.server.collector.OpcUaDtos.ServerOption;
import dev.conduit.server.collector.OpcUaDtos.ServerSpec;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.product.AccessProtocol;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.product.ProductService;
import dev.conduit.server.thingmodel.ProductProperty;
import dev.conduit.server.web.ApiException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * OPC UA 采集的连接、点表、设备设置，以及经采集程序试连、浏览、试读（V1.1-C）。
 * 与 Modbus 共用配置下发与运行情况（{@link CollectorService}）；一个产品、一台设备同时只用一种采集方式。
 */
@Service
public class OpcUaService {

    private final CollectorService collectors;
    private final ProductService productService;
    private final DeviceMapper devices;
    private final ProductMapper products;
    private final ModbusPointMapper modbusPoints;
    private final ModbusAddressMapper modbusAddresses;
    private final OpcUaServerMapper servers;
    private final OpcUaPointMapper points;
    private final OpcUaAddressMapper addresses;
    private final CollectorConfigs configs;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public OpcUaService(CollectorService collectors, ProductService productService, DeviceMapper devices,
                        ProductMapper products, ModbusPointMapper modbusPoints, ModbusAddressMapper modbusAddresses,
                        OpcUaServerMapper servers, OpcUaPointMapper points, OpcUaAddressMapper addresses,
                        CollectorConfigs configs, TransactionTemplate tx, ObjectMapper json) {
        this.collectors = collectors;
        this.productService = productService;
        this.devices = devices;
        this.products = products;
        this.modbusPoints = modbusPoints;
        this.modbusAddresses = modbusAddresses;
        this.servers = servers;
        this.points = points;
        this.addresses = addresses;
        this.configs = configs;
        this.tx = tx;
        this.json = json;
    }

    // ---- 点表

    /** 产品的点表，按录入顺序。 */
    public List<NodeSpec> points(String productKey) {
        return pointsOf(productService.require(productKey).getId()).stream().map(OpcUaService::spec).toList();
    }

    /** 整份替换点表；存了点表的产品，接入协议随之改为这一种。 */
    public List<NodeSpec> replacePoints(String productKey, List<NodeSpec> request) {
        Product product = productService.require(productKey);
        List<NodeSpec> specs = storePoints(product, request);
        collectors.notifyProduct(product.getId());
        return specs;
    }

    /** 配置迁移用：只存不通知，文件里没有的测点保留。 */
    public void mergePoints(String productKey, List<NodeSpec> request) {
        Product product = productService.require(productKey);
        Set<String> given = request.stream().filter(Objects::nonNull).map(NodeSpec::property).collect(Collectors.toSet());
        List<NodeSpec> all = new ArrayList<>(points(productKey).stream().filter(p -> !given.contains(p.property())).toList());
        all.addAll(request);
        storePoints(product, all);
    }

    private List<NodeSpec> storePoints(Product product, List<NodeSpec> request) {
        return tx.execute(status -> {
            products.lockById(product.getId());
            List<NodeSpec> checked = OpcUaRules.points(request, collectors.modelOf(product.getId()));
            if (!checked.isEmpty() && modbusPoints.exists(new LambdaQueryWrapper<ModbusPoint>()
                    .eq(ModbusPoint::getProductId, product.getId()))) {
                throw ApiException.conflict("COLLECTION_METHOD_CONFLICT", "modbus");
            }
            points.delete(new LambdaQueryWrapper<OpcUaPoint>().eq(OpcUaPoint::getProductId, product.getId()));
            checked.forEach(s -> points.insert(entity(product.getId(), s)));
            if (!checked.isEmpty()) {
                products.update(null, new LambdaUpdateWrapper<Product>().eq(Product::getId, product.getId())
                        .set(Product::getProtocol, AccessProtocol.OPCUA.name()));
            }
            return checked;
        });
    }

    private List<OpcUaPoint> pointsOf(long productId) {
        return points.selectList(new LambdaQueryWrapper<OpcUaPoint>().eq(OpcUaPoint::getProductId, productId)
                .orderByAsc(OpcUaPoint::getId));
    }

    private static OpcUaPoint entity(long productId, NodeSpec s) {
        OpcUaPoint p = new OpcUaPoint();
        p.setProductId(productId);
        p.setProperty(s.property());
        p.setNode(s.node());
        p.setScale(s.scale());
        p.setOffsetValue(s.offset());
        return p;
    }

    /** 存库的一行转成接口的样子。 */
    public static NodeSpec spec(OpcUaPoint p) {
        return new NodeSpec(p.getProperty(), p.getNode(), CollectorService.plain(p.getScale()),
                CollectorService.plain(p.getOffsetValue()));
    }

    // ---- 连接

    /** 能用来浏览选点的连接：调用者有设备管理权限的网关上的，按网关与名称排序。 */
    public List<ServerOption> serverOptions() {
        List<OpcUaServer> all = servers.selectList(new LambdaQueryWrapper<OpcUaServer>()
                .orderByAsc(OpcUaServer::getGatewayDeviceId).orderByAsc(OpcUaServer::getName));
        if (all.isEmpty()) {
            return List.of();
        }
        List<Long> gatewayIds = all.stream().map(OpcUaServer::getGatewayDeviceId).distinct().toList();
        Map<Long, Device> gateways = ScopeAccess.withPermission("device.manage", () -> devices.selectBatchIds(gatewayIds))
                .stream().collect(Collectors.toMap(Device::getId, Function.identity()));
        return all.stream().filter(s -> gateways.containsKey(s.getGatewayDeviceId())).map(s -> {
            Device g = gateways.get(s.getGatewayDeviceId());
            return new ServerOption(s.getId(), s.getName(), g.getDeviceKey(), g.getName());
        }).toList();
    }

    /** 新建连接，返回编号。 */
    public long createServer(String gatewayKey, ServerSpec request) {
        Device gateway = collectors.requireGateway(gatewayKey);
        ServerSpec spec = OpcUaRules.server(request);
        OpcUaServer server = new OpcUaServer();
        server.setGatewayDeviceId(gateway.getId());
        fill(server, spec);
        tx.executeWithoutResult(status -> {
            // 同一网关的修改排队，数量与重名才判断得准
            devices.lockById(gateway.getId());
            if (servers.selectCount(ofGateway(gateway)) >= OpcUaRules.MAX_SERVERS) {
                throw ApiException.conflict("TOO_MANY_OPCUA_SERVERS", null, OpcUaRules.MAX_SERVERS);
            }
            requireFreeName(gateway, spec.name(), null);
            servers.insert(server);
        });
        return server.getId();
    }

    /** 修改连接；信任新证书也走这里（换 fingerprint）。 */
    public void updateServer(String gatewayKey, long id, ServerSpec request) {
        Device gateway = collectors.requireGateway(gatewayKey);
        ServerSpec spec = OpcUaRules.server(request);
        tx.executeWithoutResult(status -> {
            devices.lockById(gateway.getId());
            requireServer(gateway, id);
            requireFreeName(gateway, spec.name(), id);
            // 账号与指纹可能要清空，逐列写，不用会跳过空值的 updateById
            servers.update(null, new LambdaUpdateWrapper<OpcUaServer>().eq(OpcUaServer::getId, id)
                    .set(OpcUaServer::getName, spec.name()).set(OpcUaServer::getUrl, spec.url())
                    .set(OpcUaServer::getSecurity, spec.security()).set(OpcUaServer::getAccount, spec.account())
                    .set(OpcUaServer::getFingerprint, spec.fingerprint()));
        });
        collectors.notifyChanged(List.of(gateway));
    }

    /** 删除连接；还有设备在用时拒绝。 */
    public void deleteServer(String gatewayKey, long id) {
        Device gateway = collectors.requireGateway(gatewayKey);
        tx.executeWithoutResult(status -> {
            devices.lockById(gateway.getId());
            requireServer(gateway, id);
            // 已改绑到别的网关的设备不算：它们的这条设置早就不起作用
            List<OpcUaAddress> using = addresses.selectList(new LambdaQueryWrapper<OpcUaAddress>()
                    .eq(OpcUaAddress::getServerId, id));
            long count = using.isEmpty() ? 0 : collectors.unscopedCount(gateway, using.stream()
                    .map(OpcUaAddress::getDeviceId).toList());
            if (count > 0) {
                throw ApiException.conflict("OPCUA_SERVER_IN_USE", null, count);
            }
            servers.deleteById(id);
        });
    }

    private static LambdaQueryWrapper<OpcUaServer> ofGateway(Device gateway) {
        return new LambdaQueryWrapper<OpcUaServer>().eq(OpcUaServer::getGatewayDeviceId, gateway.getId());
    }

    private OpcUaServer requireServer(Device gateway, Long id) {
        OpcUaServer server = id == null ? null : servers.selectOne(ofGateway(gateway).eq(OpcUaServer::getId, id));
        if (server == null) {
            throw ApiException.notFound("OPCUA_SERVER_NOT_FOUND");
        }
        return server;
    }

    private void requireFreeName(Device gateway, String name, Long except) {
        if (servers.exists(ofGateway(gateway).eq(OpcUaServer::getName, name).ne(except != null, OpcUaServer::getId, except))) {
            throw ApiException.conflict("OPCUA_SERVER_NAME_EXISTS", null, name).with("path", "name");
        }
    }

    private static void fill(OpcUaServer server, ServerSpec spec) {
        server.setName(spec.name());
        server.setUrl(spec.url());
        server.setSecurity(spec.security());
        server.setAccount(spec.account());
        server.setFingerprint(spec.fingerprint());
    }

    // ---- 设备

    /** 设置或去掉一批子设备的采集，全有或全无；原来的 Modbus 地址随之去掉。 */
    public void setAddresses(String gatewayKey, List<OpcUaDeviceAddress> request) {
        Device gateway = collectors.requireGateway(gatewayKey);
        Map<String, Device> children = collectors.children(gateway).stream()
                .collect(Collectors.toMap(Device::getDeviceKey, Function.identity()));
        Map<Long, OpcUaAddress> next = new HashMap<>();
        for (OpcUaDeviceAddress item : request) {
            Device d = item == null || item.deviceKey() == null ? null : children.get(item.deviceKey());
            if (d == null) {
                throw ApiException.badRequest("NOT_A_SUB_DEVICE", null, item == null ? "" : Objects.toString(item.deviceKey(), ""));
            }
            next.put(d.getId(), item.address() == null ? null : address(gateway, d, item.address()));
        }
        if (next.isEmpty()) {
            return;
        }
        List<Long> ids = next.keySet().stream().sorted().toList();
        List<Long> switched = next.entrySet().stream().filter(e -> e.getValue() != null).map(Map.Entry::getKey).toList();
        tx.executeWithoutResult(status -> {
            // 先网关后设备：与删除连接排队，不会存进一个刚被删掉的连接
            devices.lockById(gateway.getId());
            next.values().stream().filter(Objects::nonNull).map(OpcUaAddress::getServerId).distinct()
                    .forEach(id -> requireServer(gateway, id));
            ids.forEach(devices::lockById);
            addresses.deleteBatchIds(ids);
            if (!switched.isEmpty()) {
                modbusAddresses.deleteBatchIds(switched);
            }
            next.values().stream().filter(Objects::nonNull).forEach(addresses::insert);
        });
        collectors.notifyChanged(List.of(gateway));
    }

    private OpcUaAddress address(Device gateway, Device d, OpcUaAddressSpec spec) {
        OpcUaAddress a = new OpcUaAddress();
        a.setDeviceId(d.getId());
        a.setServerId(requireServer(gateway, spec.serverId()).getId());
        a.setNodeKey(OpcUaRules.nodeKey(d.getDeviceKey(), spec.nodeKey()));
        a.setIntervalSeconds(OpcUaRules.interval(d.getDeviceKey(), spec.intervalSeconds()));
        return a;
    }

    // ---- 经采集程序执行

    /** 试连：可以是还没保存的连接。返回编号，用它取结果。 */
    public String test(String gatewayKey, ServerSpec request) {
        Device gateway = collectors.requireGateway(gatewayKey);
        // 试连时名称可能还没填
        ServerSpec spec = OpcUaRules.server(new ServerSpec(request.name() == null || request.name().isBlank() ? "-"
                : request.name(), request.url(), request.security(), request.account(), request.fingerprint()));
        OpcUaServer server = new OpcUaServer();
        server.setId(0L);
        fill(server, spec);
        return ask(gateway, "opcuaTest", body -> body.set("server", configs.server(server)));
    }

    /** 浏览一层。 */
    public String browse(String gatewayKey, BrowseRequest request) {
        Device gateway = collectors.requireGateway(gatewayKey);
        OpcUaServer server = requireServer(gateway, request.serverId());
        String node = OpcUaRules.browseNode(request.node());
        return ask(gateway, "opcuaBrowse", body -> {
            body.set("server", configs.server(server));
            if (node != null) {
                body.put("node", node);
            }
            body.put("offset", request.offset() == null ? 0 : Math.max(0, request.offset()));
        });
    }

    /** 试读一台设备，不保存、不上报。 */
    public String read(String gatewayKey, OpcUaReadRequest request) {
        Device gateway = collectors.requireGateway(gatewayKey);
        Device device = collectors.children(gateway).stream().filter(d -> d.getDeviceKey().equals(request.deviceKey()))
                .findFirst().orElseThrow(() -> ApiException.badRequest("NOT_A_SUB_DEVICE", null,
                        Objects.toString(request.deviceKey(), "")));
        OpcUaAddress address = request.address() != null ? address(gateway, device, request.address())
                : addresses.selectById(device.getId());
        OpcUaServer server = requireServer(gateway, address == null ? null : address.getServerId());
        Map<String, ProductProperty> model = collectors.modelOf(device.getProductId());
        List<OpcUaPoint> list = request.points() == null ? pointsOf(device.getProductId())
                : OpcUaRules.points(request.points(), model).stream().map(s -> entity(device.getProductId(), s)).toList();
        if (list.isEmpty()) {
            throw ApiException.badRequest("NO_MODBUS_POINTS");
        }
        return ask(gateway, "opcuaRead", body -> {
            body.set("server", configs.server(server));
            if (address.getNodeKey() != null) {
                body.put("nodeKey", address.getNodeKey());
            }
            ArrayNode nodes = body.putArray("points");
            list.stream().limit(CollectorService.MAX_TEST_POINTS)
                    .forEach(p -> nodes.add(configs.point(p, model.get(p.getProperty()).getDataType().name())));
        });
    }

    private String ask(Device gateway, String method, java.util.function.Consumer<ObjectNode> fill) {
        // 不在线（含从没连上来过）时由 ask 说明，不误报成版本太旧
        if (collectors.online(gateway.getDeviceKey()) && !collectors.supports(gateway.getDeviceKey(), "opcua")) {
            throw ApiException.conflict("COLLECTOR_TOO_OLD");
        }
        return collectors.ask(gateway, method, fill);
    }

    /** 取试连、浏览或试读的结果；内容由现场给出，只取认识的字段。 */
    public ResultView result(String gatewayKey, String id) {
        JsonNode body = collectors.answer(gatewayKey, id);
        return new ResultView(id, body.path("done").asBoolean(), text(body, "error"), text(body, "detail"),
                text(body, "serverName"), object(body, "serverCertificate"), object(body, "collectorCertificate"),
                array(body, "nodes"), body.path("more").asBoolean(), array(body, "points"));
    }

    private static String text(JsonNode body, String field) {
        return body.path(field).isTextual() ? body.path(field).asText() : null;
    }

    private static JsonNode object(JsonNode body, String field) {
        return body.path(field).isObject() ? body.path(field) : null;
    }

    private JsonNode array(JsonNode body, String field) {
        return body.path(field).isArray() ? body.path(field) : json.createArrayNode();
    }
}
