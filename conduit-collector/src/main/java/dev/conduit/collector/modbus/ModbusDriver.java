package dev.conduit.collector.modbus;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.collector.config.CollectorConfig;
import dev.conduit.collector.config.CollectorConfig.Device;
import dev.conduit.collector.config.CollectorConfig.Framing;
import dev.conduit.collector.config.Point;
import dev.conduit.collector.modbus.ReadPlan.Block;
import dev.conduit.collector.poll.Driver;
import dev.conduit.collector.poll.EndpointPoller;
import dev.conduit.collector.poll.PollTask;
import dev.conduit.collector.poll.ReadError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Modbus 采集（V1.1-B）：同一个网络地址上的设备共用一条连接、依次读；试读也排在这条连接上。 */
public final class ModbusDriver implements Driver {

    private static final int TIMEOUT_MILLIS = 3000;
    private static final Logger log = LoggerFactory.getLogger(ModbusDriver.class);

    private final ObjectMapper json;
    private final Map<Endpoint, EndpointPoller<ModbusClient>> pollers = new HashMap<>();

    /** 网络地址。 */
    private record Endpoint(String host, int port, Framing framing) {

        static Endpoint of(Device d) {
            return new Endpoint(d.host(), d.port(), d.framing() == null ? Framing.TCP : d.framing());
        }

        ModbusClient connect() {
            return new ModbusClient(host, port, framing, TIMEOUT_MILLIS);
        }
    }

    public ModbusDriver(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public synchronized void apply(CollectorConfig config, EndpointPoller.Listener listener) {
        close();
        Map<String, List<Point>> points = new HashMap<>();
        config.products().forEach(p -> points.put(p.productKey(), p.points()));
        Map<Endpoint, List<PollTask<ModbusClient>>> byEndpoint = new LinkedHashMap<>();
        for (Device d : config.devices()) {
            List<Point> mine = points.getOrDefault(d.productKey(), List.of());
            if (!mine.isEmpty()) {
                byEndpoint.computeIfAbsent(Endpoint.of(d), e -> new ArrayList<>()).add(new PollTask<>(d.deviceKey(),
                        d.productKey(), d.intervalSeconds(), new ModbusDeviceReader(d.unitId(), mine)::read));
            }
        }
        byEndpoint.forEach((endpoint, tasks) -> {
            EndpointPoller<ModbusClient> poller = new EndpointPoller<>(endpoint.host() + ":" + endpoint.port(),
                    endpoint.connect(), tasks, listener);
            pollers.put(endpoint, poller);
            poller.start();
        });
        if (!byEndpoint.isEmpty()) {
            log.info("Reading {} Modbus devices at {} addresses", config.devices().size(), byEndpoint.size());
        }
    }

    /** 试读：按请求里的地址与测点读一次，逐个返回原始值与换算后的值，不影响正在用的配置，也不上报数据。 */
    @Override
    public boolean request(JsonNode root, Consumer<ObjectNode> reply) {
        if (!"read".equals(root.path("method").asText())) {
            return false;
        }
        String id = root.path("id").asText();
        Device device;
        List<Point> points;
        try {
            device = json.treeToValue(root.path("device"), Device.class);
            points = List.of(json.treeToValue(root.path("points"), Point[].class));
        } catch (JsonProcessingException | RuntimeException e) {
            log.warn("Cannot understand the test read request: {}", e.getMessage());
            return true;
        }
        Consumer<ModbusClient> task = client -> reply.accept(testRead(id, device, points, client));
        Endpoint endpoint = Endpoint.of(device);
        EndpointPoller<ModbusClient> poller;
        synchronized (this) {
            poller = pollers.get(endpoint);
        }
        if (poller != null) {
            poller.submit(task);
        } else {
            Thread.ofVirtual().name("test-read").start(() -> {
                try (ModbusClient client = endpoint.connect()) {
                    task.accept(client);
                }
            });
        }
        return true;
    }

    private ObjectNode testRead(String id, Device device, List<Point> points, ModbusClient client) {
        ObjectNode body = json.createObjectNode().put("method", "readResult").put("id", id);
        ArrayNode items = body.putArray("points");
        ReadError fatal = null;
        for (Block b : ReadPlan.single(points)) {
            Point p = b.points().getFirst();
            ObjectNode n = items.addObject().put("property", p.property());
            if (fatal != null) {
                n.put("error", fatal.name());
                continue;
            }
            try {
                byte[] data = client.read(device.unitId(), b.area(), b.address(), b.count());
                n.put("hex", HexFormat.ofDelimiter(" ").withUpperCase().formatHex(data));
                BigDecimal raw = PointDecoder.raw(p, data, b.address());
                if (raw != null) {
                    n.put("raw", raw);
                    n.set("value", json.valueToTree(PointDecoder.decode(p, data, b.address())));
                }
            } catch (IOException e) {
                ReadError error = ModbusDeviceReader.reason(e);
                n.put("error", error.name());
                // 设备读不通就不逐个等超时了
                fatal = error == ReadError.BAD_ADDRESS ? null : error;
            }
        }
        return body;
    }

    @Override
    public synchronized void close() {
        pollers.values().forEach(EndpointPoller::close);
        pollers.clear();
    }
}
