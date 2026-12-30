package dev.conduit.collector.opcua;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.collector.config.CollectorConfig;
import dev.conduit.collector.config.OpcUaConfig;
import dev.conduit.collector.config.OpcUaConfig.Device;
import dev.conduit.collector.config.OpcUaConfig.Node;
import dev.conduit.collector.config.OpcUaConfig.Server;
import dev.conduit.collector.poll.Driver;
import dev.conduit.collector.poll.EndpointPoller;
import dev.conduit.collector.poll.PollTask;
import dev.conduit.collector.poll.ReadError;
import dev.conduit.collector.poll.ReadResult;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * OPC UA 采集（V1.1-C）：每个服务器一条连接，它下面的设备依次读。另外执行平台的试读、测试连接与浏览；
 * 试读与浏览在这个服务器已经有连接时共用它，测试连接总是新建一条，才能看出现在到底连不连得上。
 */
public final class OpcUaDriver implements Driver {

    private static final Logger log = LoggerFactory.getLogger(OpcUaDriver.class);

    private final ObjectMapper json;
    private final Path dataDir;
    private final String gatewayKey;
    private final Map<String, Account> accounts;
    private final Map<Long, Running> running = new TreeMap<>();
    private ClientIdentity identity;

    private record Running(Server server, OpcUaConnection connection, EndpointPoller<OpcUaConnection> poller) {
    }

    /**
     * @param gatewayKey 网关的 Key，写进证书名称
     * @param accounts   现场配置的登录账号，名称为大写
     */
    public OpcUaDriver(ObjectMapper json, Path dataDir, String gatewayKey, Map<String, Account> accounts) {
        this.json = json;
        this.dataDir = dataDir;
        this.gatewayKey = gatewayKey;
        this.accounts = Map.copyOf(accounts);
    }

    @Override
    public synchronized void apply(CollectorConfig config, EndpointPoller.Listener listener) {
        close();
        OpcUaConfig opcua = config.opcua();
        Map<String, List<Node>> points = new HashMap<>();
        opcua.products().forEach(p -> points.put(p.productKey(), p.points()));
        Map<Long, List<PollTask<OpcUaConnection>>> byServer = new LinkedHashMap<>();
        for (Device d : opcua.devices()) {
            List<Node> mine = points.getOrDefault(d.productKey(), List.of());
            if (!mine.isEmpty()) {
                byServer.computeIfAbsent(d.server(), k -> new ArrayList<>()).add(new PollTask<>(d.deviceKey(),
                        d.productKey(), d.intervalSeconds(), c -> read(c, mine, d.nodeKey())));
            }
        }
        for (Server s : opcua.servers()) {
            List<PollTask<OpcUaConnection>> tasks = byServer.get(s.id());
            if (tasks == null) {
                continue;
            }
            OpcUaConnection connection;
            try {
                connection = connection(s);
            } catch (IOException | GeneralSecurityException e) {
                log.error("Cannot use the OPC UA certificate in the data directory, OPC UA devices are not read", e);
                return;
            }
            EndpointPoller<OpcUaConnection> poller = new EndpointPoller<>(s.url(), connection, tasks, listener);
            running.put(s.id(), new Running(s, connection, poller));
            poller.start();
        }
        if (!running.isEmpty()) {
            log.info("Reading {} OPC UA devices on {} servers", opcua.devices().size(), running.size());
        }
    }

    private synchronized OpcUaConnection connection(Server s) throws IOException, GeneralSecurityException {
        if (identity == null) {
            identity = ClientIdentity.loadOrCreate(dataDir, gatewayKey);
        }
        return new OpcUaConnection(s, identity, accounts);
    }

    private static ReadResult read(OpcUaConnection connection, List<Node> points, String nodeKey) {
        List<DataValue> read;
        try {
            read = connection.read(points.stream().map(p -> p.nodeOf(nodeKey)).toList());
        } catch (OpcUaException e) {
            return ReadResult.failed(e.reason());
        }
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, ReadError> bad = new TreeMap<>();
        for (int i = 0; i < points.size(); i++) {
            ValueDecoder.Decoded d = ValueDecoder.decode(points.get(i), read.get(i));
            if (d.error() != null) {
                bad.put(points.get(i).property(), d.error());
            } else if (d.value() != null) {
                values.put(points.get(i).property(), d.value());
            }
        }
        return ReadResult.of(values, bad);
    }

    // ---- 平台的请求

    @Override
    public boolean request(JsonNode root, Consumer<ObjectNode> reply) {
        String method = root.path("method").asText();
        if (!method.equals("opcuaRead") && !method.equals("opcuaTest") && !method.equals("opcuaBrowse")) {
            return false;
        }
        ObjectNode body = json.createObjectNode().put("method", "readResult").put("id", root.path("id").asText());
        Server server;
        List<Node> points;
        try {
            server = json.treeToValue(root.path("server"), Server.class);
            points = root.has("points") ? List.of(json.treeToValue(root.path("points"), Node[].class)) : List.of();
        } catch (JsonProcessingException | RuntimeException e) {
            log.warn("Cannot understand the OPC UA request: {}", e.getMessage());
            return true;
        }
        Consumer<OpcUaConnection> task = connection -> {
            try {
                switch (method) {
                    case "opcuaRead" -> testRead(connection, points, root.path("nodeKey").asText(null), body);
                    case "opcuaBrowse" -> OpcUaBrowser.browse(connection, root.path("node").asText(null),
                            Math.max(0, root.path("offset").asInt()), body);
                    default -> connection.connected();
                }
            } catch (OpcUaException e) {
                error(body, e.reason(), e.getMessage());
            } catch (RuntimeException e) {
                log.warn("OPC UA request failed", e);
                error(body, ReadError.DEVICE_ERROR, null);
            }
            certificates(body, connection.state());
            reply.accept(body.put("done", true));
        };
        Running current;
        synchronized (this) {
            current = running.get(server.id());
        }
        if (current != null && current.server().equals(server) && !method.equals("opcuaTest")) {
            current.poller().submit(task);
            return true;
        }
        Thread.ofVirtual().name("opcua-request").start(() -> {
            try (OpcUaConnection connection = connection(server)) {
                task.accept(connection);
            } catch (IOException | GeneralSecurityException e) {
                log.error("Cannot use the OPC UA certificate in the data directory", e);
                error(body, ReadError.DEVICE_ERROR, "collector certificate");
                reply.accept(body.put("done", true));
            }
        });
        return true;
    }

    private void testRead(OpcUaConnection connection, List<Node> points, String nodeKey, ObjectNode body) throws OpcUaException {
        List<String> nodes = points.stream().map(p -> p.nodeOf(nodeKey)).toList();
        List<DataValue> read = connection.read(nodes);
        ArrayNode items = body.putArray("points");
        for (int i = 0; i < nodes.size(); i++) {
            ObjectNode n = items.addObject().put("property", points.get(i).property()).put("node", nodes.get(i));
            OpcUaBrowser.describe(read.get(i), n);
            ValueDecoder.Decoded d = ValueDecoder.decode(points.get(i), read.get(i));
            if (d.error() != null) {
                n.put("error", d.error().name());
            } else if (d.value() != null) {
                n.set("value", json.valueToTree(d.value()));
            }
        }
    }

    private static void error(ObjectNode body, ReadError error, String detail) {
        body.put("error", error.name());
        if (detail != null) {
            body.put("detail", detail);
        }
    }

    /** 服务器的证书供用户确认；自己的证书供用户在服务器上核对。 */
    private void certificates(ObjectNode body, OpcUaConnection.State state) {
        if (state.serverName() != null) {
            body.put("serverName", state.serverName());
        }
        if (state.certificate() != null) {
            describe(body.putObject("serverCertificate"), state.certificate());
        }
        describe(body.putObject("collectorCertificate"), identity.certificate());
    }

    private static void describe(ObjectNode n, X509Certificate c) {
        n.put("subject", c.getSubjectX500Principal().getName()).put("notBefore", c.getNotBefore().getTime())
                .put("notAfter", c.getNotAfter().getTime()).put("fingerprint", Fingerprints.of(c));
    }

    @Override
    public synchronized void report(ObjectNode body) {
        if (running.isEmpty()) {
            return;
        }
        ArrayNode servers = body.putArray("servers");
        running.forEach((id, r) -> {
            OpcUaConnection.State s = r.connection().state();
            ObjectNode n = servers.addObject().put("id", id).put("connected", s.connected());
            if (s.error() != null) {
                error(n, s.error(), s.detail());
            }
            if (s.error() == ReadError.SERVER_CERT_CHANGED && s.certificate() != null) {
                describe(n.putObject("serverCertificate"), s.certificate());
            }
        });
    }

    @Override
    public synchronized void close() {
        running.values().forEach(r -> r.poller().close());
        running.clear();
    }
}
