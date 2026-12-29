package dev.conduit.collector;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.core.JsonGenerator;
import dev.conduit.collector.config.CollectorConfig;
import dev.conduit.collector.config.CollectorConfig.Device;
import dev.conduit.collector.config.Point;
import dev.conduit.collector.modbus.ModbusClient;
import dev.conduit.collector.modbus.PointDecoder;
import dev.conduit.collector.modbus.ReadPlan;
import dev.conduit.collector.poll.DeviceReader;
import dev.conduit.collector.poll.DeviceStatus;
import dev.conduit.collector.poll.EndpointPoller;
import dev.conduit.collector.poll.EndpointPoller.Endpoint;
import dev.conduit.collector.poll.ReadError;
import dev.conduit.collector.poll.StatusBoard;
import dev.conduit.collector.store.FileQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 采集程序的核心（V1.1-B，不含 MQTT 连接）：按平台下发的配置轮询设备，读到的数据先写本地再发给平台，
 * 平台确认后才删；向平台报告每台设备的读取情况；执行试读。
 *
 * <p>配置同样存在本地：平台连不上时重启，仍按上次的配置继续采集。
 */
public final class Collector implements AutoCloseable {

    /** 平台一条批量上报的上限：200 个条目、256 KB，留出外层的余量。 */
    private static final int MAX_ITEMS = 200;
    private static final int MAX_BYTES = 250_000;
    private static final long ACK_TIMEOUT_MILLIS = 30_000;
    private static final Logger log = LoggerFactory.getLogger(Collector.class);
    static final ObjectMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN).build();

    private final Uplink uplink;
    private final Path configFile;
    private final FileQueue queue;
    private final StatusBoard board = new StatusBoard();
    private final Map<Endpoint, EndpointPoller> pollers = new HashMap<>();
    private final String batchPrefix = "c-" + Long.toString(System.currentTimeMillis(), 36) + "-";
    private CollectorConfig config = CollectorConfig.EMPTY;
    private Map<String, String> codecs = Map.of();
    private boolean connected;
    private long batchSeq;
    private String inFlightId;
    private byte[] inFlight;
    private long inFlightAt;

    /**
     * @param dataDir 本地数据目录：没发出去的数据与配置
     */
    public Collector(Uplink uplink, Path dataDir, FileQueue queue) {
        this.uplink = uplink;
        this.queue = queue;
        this.configFile = dataDir.resolve("config.json");
        if (Files.exists(configFile)) {
            try {
                apply(JSON.readValue(configFile.toFile(), CollectorConfig.class));
            } catch (IOException | RuntimeException e) {
                log.warn("Cannot read the saved configuration, waiting for the platform: {}", e.getMessage());
            }
        }
    }

    // ---- 平台连接

    /** 连上平台且订阅已生效：取配置，并为当前读得到的设备报上线（平台不记得网关重连前的子设备状态）。 */
    public synchronized void onConnected() {
        connected = true;
        // 之前发出但没有收到确认的，立即重发
        inFlightAt = 0;
        requestConfig();
        presence("up/sub/login", board.online());
        reportStatus(true);
    }

    public synchronized void onDisconnected() {
        connected = false;
    }

    /** 问平台有没有新配置，带上现有版本；平台只在不同时回。 */
    public synchronized void requestConfig() {
        ObjectNode body = JSON.createObjectNode().put("method", "get");
        body.put("version", config.version());
        uplink.publish("up/collector", bytes(body));
    }

    /**
     * 处理平台发来的报文。
     *
     * @param suffix topic 在 {@code conduit/{pk}/{dk}/} 之后的部分
     */
    public void onMessage(String suffix, byte[] payload) {
        JsonNode root;
        try {
            root = JSON.readTree(payload);
        } catch (IOException e) {
            log.warn("Ignoring an unreadable message on {}", suffix);
            return;
        }
        switch (suffix) {
            case "down/sub/ack" -> acknowledged(root.path("id").asText());
            case "down/collector" -> {
                switch (root.path("method").asText()) {
                    case "config" -> received(root);
                    case "changed" -> requestConfig();
                    case "read" -> testRead(root);
                    default -> log.debug("Ignoring collector method {}", root.path("method").asText());
                }
            }
            default -> log.debug("Ignoring {}", suffix);
        }
    }

    // ---- 配置

    private synchronized void received(JsonNode root) {
        CollectorConfig next;
        try {
            next = JSON.treeToValue(root, CollectorConfig.class);
        } catch (JsonProcessingException | RuntimeException e) {
            // 平台给了这个版本不认识的内容（多半是程序太旧）：继续用现在的配置
            log.error("Cannot use the new configuration, keeping the current one; is this program too old? {}",
                    e.getMessage());
            return;
        }
        if (next.version() == null || next.version().equals(config.version())) {
            return;
        }
        try {
            Path tmp = configFile.resolveSibling("config.json.tmp");
            Files.write(tmp, JSON.writeValueAsBytes(next));
            Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("Cannot save the configuration locally: {}", e.toString());
        }
        List<String> removed = board.online().stream()
                .filter(k -> next.devices().stream().noneMatch(d -> d.deviceKey().equals(k))).toList();
        apply(next);
        presence("up/sub/logout", removed);
        reportStatus(true);
    }

    private void apply(CollectorConfig next) {
        pollers.values().forEach(EndpointPoller::close);
        pollers.clear();
        config = next;
        Map<String, List<Point>> points = new HashMap<>();
        Map<String, String> formats = new HashMap<>();
        next.products().forEach(p -> {
            points.put(p.productKey(), p.points());
            formats.put(p.productKey(), p.codec());
        });
        codecs = formats;
        board.keepOnly(next.devices().stream().map(Device::deviceKey).toList());
        Map<Endpoint, List<Device>> byEndpoint = new LinkedHashMap<>();
        for (Device d : next.devices()) {
            if (!points.getOrDefault(d.productKey(), List.of()).isEmpty()) {
                byEndpoint.computeIfAbsent(endpoint(d), e -> new ArrayList<>()).add(d);
            }
        }
        byEndpoint.forEach((endpoint, devices) -> {
            EndpointPoller poller = new EndpointPoller(endpoint, devices, d -> points.get(d.productKey()), this::onRead);
            pollers.put(endpoint, poller);
            poller.start();
        });
        log.info("Using configuration {}: {} devices at {} addresses", next.version(), next.devices().size(),
                byEndpoint.size());
    }

    private static Endpoint endpoint(Device d) {
        return new Endpoint(d.host(), d.port(), d.framing() == null ? CollectorConfig.Framing.TCP : d.framing());
    }

    // ---- 数据

    private void onRead(Device device, long at, DeviceReader.Result r) {
        if (!r.values().isEmpty()) {
            ObjectNode entry = JSON.createObjectNode().put("deviceKey", device.deviceKey()).put("ts", at);
            ObjectNode target = "flat-json".equals(codecs.get(device.productKey())) ? entry : entry.putObject("params");
            r.values().forEach((k, v) -> target.set(k, JSON.valueToTree(v)));
            try {
                queue.append(new String(bytes(entry), StandardCharsets.UTF_8));
            } catch (IOException e) {
                log.error("Cannot write to the local data directory, this reading is lost: {}", e.toString());
            }
        }
        StatusBoard.Change change = board.update(device.deviceKey(), r, at);
        if (change == StatusBoard.Change.NONE) {
            return;
        }
        synchronized (this) {
            if (change == StatusBoard.Change.WENT_ONLINE) {
                log.info("Device {} is readable", device.deviceKey());
                presence("up/sub/login", List.of(device.deviceKey()));
            } else if (change == StatusBoard.Change.WENT_OFFLINE) {
                log.warn("Device {} cannot be read: {}", device.deviceKey(), r.error());
                presence("up/sub/logout", List.of(device.deviceKey()));
            }
        }
    }

    /** 报子设备上下线。没连上平台时不发：连上后按当时的情况统一报。 */
    private void presence(String suffix, List<String> deviceKeys) {
        if (!connected || deviceKeys.isEmpty()) {
            return;
        }
        for (int from = 0; from < deviceKeys.size(); from += MAX_ITEMS) {
            ObjectNode body = JSON.createObjectNode();
            ArrayNode devices = body.putArray("devices");
            deviceKeys.subList(from, Math.min(deviceKeys.size(), from + MAX_ITEMS)).forEach(devices::add);
            uplink.publish(suffix, bytes(body));
        }
    }

    /**
     * 发一批本地数据，由驱动线程反复调用。同一时间只有一批在等确认：没确认就按原样重发，顺序不乱。
     *
     * @return 是否发出了一批
     */
    public synchronized boolean send(long now) throws IOException {
        if (!connected || inFlight != null && now - inFlightAt < ACK_TIMEOUT_MILLIS) {
            return false;
        }
        if (inFlight == null) {
            List<String> entries = queue.peek(MAX_ITEMS, MAX_BYTES);
            if (entries.isEmpty()) {
                return false;
            }
            inFlightId = batchPrefix + ++batchSeq;
            inFlight = ("{\"id\":\"" + inFlightId + "\",\"devices\":[" + String.join(",", entries) + "]}")
                    .getBytes(StandardCharsets.UTF_8);
        }
        inFlightAt = now;
        return uplink.publish("up/sub/property", inFlight);
    }

    private synchronized void acknowledged(String id) {
        if (inFlight == null || !id.equals(inFlightId)) {
            return;
        }
        inFlight = null;
        try {
            queue.commit();
        } catch (IOException e) {
            // 位置没记下来只会在重启后重发，平台按设备与时间覆盖
            log.warn("Cannot save the sending position: {}", e.toString());
        }
    }

    // ---- 状态

    /** 报告读取情况。 */
    public synchronized void reportStatus(boolean force) {
        if (!connected || !force && !board.changed()) {
            return;
        }
        ObjectNode body = JSON.createObjectNode().put("method", "status");
        body.put("version", config.version());
        body.put("pendingBytes", queue.pendingBytes()).put("droppedBytes", queue.droppedBytes());
        ArrayNode items = body.putArray("devices");
        board.snapshot().forEach((key, s) -> {
            ObjectNode n = items.addObject().put("deviceKey", key).put("online", s.online()).put("lastAt", s.lastAt());
            if (s.lastOkAt() > 0) {
                n.put("lastOkAt", s.lastOkAt());
            }
            if (s.error() != null) {
                n.put("error", s.error().name());
            }
            if (!s.pointErrors().isEmpty()) {
                ArrayNode bad = n.putArray("badPoints");
                s.pointErrors().keySet().forEach(bad::add);
            }
        });
        if (uplink.publish("up/collector", bytes(body))) {
            board.reported();
        }
    }

    // ---- 试读

    /** 按请求里的地址与测点读一次，逐个返回原始值与换算后的值，不影响正在用的配置，也不上报数据。 */
    private void testRead(JsonNode root) {
        String id = root.path("id").asText();
        Device device;
        List<Point> points;
        try {
            device = JSON.treeToValue(root.path("device"), Device.class);
            points = List.of(JSON.treeToValue(root.path("points"), Point[].class));
        } catch (JsonProcessingException | RuntimeException e) {
            log.warn("Cannot understand the test read request: {}", e.getMessage());
            return;
        }
        Consumer<ModbusClient> task = client -> uplink.publish("up/collector", bytes(testRead(id, device, points, client)));
        EndpointPoller poller;
        synchronized (this) {
            poller = pollers.get(endpoint(device));
        }
        if (poller != null) {
            poller.submit(task);
        } else {
            Thread.ofVirtual().name("test-read").start(() -> {
                Endpoint e = endpoint(device);
                try (ModbusClient client = new ModbusClient(e.host(), e.port(), e.framing(), 3000)) {
                    task.accept(client);
                }
            });
        }
    }

    private static ObjectNode testRead(String id, Device device, List<Point> points, ModbusClient client) {
        ObjectNode body = JSON.createObjectNode().put("method", "readResult").put("id", id);
        ArrayNode items = body.putArray("points");
        ReadError fatal = null;
        for (ReadPlan.Block b : ReadPlan.single(points)) {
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
                    n.set("value", JSON.valueToTree(PointDecoder.decode(p, data, b.address())));
                }
            } catch (IOException e) {
                ReadError error = DeviceReader.reason(e);
                n.put("error", error.name());
                // 设备读不通就不逐个等超时了
                fatal = error == ReadError.BAD_ADDRESS ? null : error;
            }
        }
        return body;
    }

    private static byte[] bytes(JsonNode node) {
        try {
            return JSON.writeValueAsBytes(node);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 当前配置的版本，没有为 null。 */
    public synchronized String version() {
        return config.version();
    }

    @Override
    public synchronized void close() {
        pollers.values().forEach(EndpointPoller::close);
        pollers.clear();
    }

    /** 供测试查看某台设备的读取情况。 */
    DeviceStatus status(String deviceKey) {
        return board.snapshot().get(deviceKey);
    }
}
