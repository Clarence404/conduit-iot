package dev.conduit.collector.opcua;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.collector.Collector;
import dev.conduit.collector.store.FileQueue;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;

/** OPC UA 采集从配置到上报的整个过程，对着真实 TCP 上的服务器。 */
class OpcUaCollectorTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** 命名空间地址里带分号，写在节点里要转义。 */
    private static final String NSU = "nsu=urn:test:plc%3B1;s=";
    private static final String NONE = "\"security\":\"NONE\"";
    @TempDir
    Path dir;
    private final List<Map.Entry<String, JsonNode>> sent = new CopyOnWriteArrayList<>();
    private FakeOpcUaServer plc;
    private FileQueue queue;
    private Collector collector;
    private ClientIdentity identity;

    @BeforeEach
    void start() throws Exception {
        plc = new FakeOpcUaServer(0);
        identity = ClientIdentity.loadOrCreate(dir, "gw-1");
        queue = new FileQueue(dir.resolve("queue"), 1 << 20, Duration.ofDays(7));
        collector = new Collector((suffix, payload) -> {
            try {
                return sent.add(Map.entry(suffix, JSON.readTree(payload)));
            } catch (java.io.IOException e) {
                throw new AssertionError("not JSON", e);
            }
        }, dir, queue, Collector.drivers(dir, "gw-1", Map.of("PLC1", new Account("reader", "secret-1"),
                "WRONG", new Account("reader", "nope"))));
        collector.onConnected();
    }

    @AfterEach
    void stop() throws Exception {
        collector.close();
        queue.close();
        plc.close();
    }

    private String server(String rest) {
        return "{\"id\":5,\"url\":\"" + plc.url() + "\"," + rest + "}";
    }

    private String secure(String fingerprint, String account) {
        return server("\"security\":\"SIGN_AND_ENCRYPT\"" + (fingerprint == null ? "" : ",\"fingerprint\":\"" + fingerprint + "\"")
                + (account == null ? "" : ",\"account\":\"" + account + "\""));
    }

    private static String point(String property, String type, String node) {
        return "{\"property\":\"%s\",\"propertyType\":\"%s\",\"node\":\"%s\"}".formatted(property, type, node);
    }

    private static String device(String key, String nodeKey) {
        return "{\"deviceKey\":\"%s\",\"productKey\":\"pk\",\"server\":5,\"nodeKey\":\"%s\",\"intervalSeconds\":1}"
                .formatted(key, nodeKey);
    }

    private void config(String version, String server, String points, String devices) {
        message("""
                {"method":"config","version":"%s","products":[],"devices":[],"opcua":{"servers":[%s],
                 "products":[{"productKey":"pk","codec":"standard-json","points":[%s]}],"devices":[%s]}}"""
                .formatted(version, server, points, devices));
    }

    private void message(String json) {
        collector.onMessage("down/collector", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long end = System.currentTimeMillis() + 15_000;
        while (!condition.getAsBoolean()) {
            assertThat(System.currentTimeMillis()).as("timed out").isLessThan(end);
            Thread.sleep(20);
        }
    }

    private List<JsonNode> of(String suffix) {
        return sent.stream().filter(e -> e.getKey().equals(suffix)).map(Map.Entry::getValue).toList();
    }

    /** 发一个请求并等结果。 */
    private JsonNode ask(String method, String server, String rest) throws Exception {
        String id = method + sent.size();
        message("{\"method\":\"%s\",\"id\":\"%s\",\"server\":%s%s}".formatted(method, id, server, rest));
        await(() -> of("up/collector").stream().anyMatch(n -> n.path("id").asText().equals(id)));
        return of("up/collector").stream().filter(n -> n.path("id").asText().equals(id)).findFirst().orElseThrow();
    }

    private JsonNode status() {
        collector.reportStatus(true);
        return of("up/collector").stream().filter(n -> n.path("method").asText().equals("status")).toList().getLast();
    }

    private JsonNode params(String deviceKey) throws Exception {
        collector.send(System.currentTimeMillis());
        for (JsonNode batch : of("up/sub/property")) {
            for (JsonNode d : batch.path("devices")) {
                if (d.path("deviceKey").asText().equals(deviceKey)) {
                    return d.path("params");
                }
            }
        }
        return null;
    }

    /** 各种类型逐个相同；两台同型号设备共用一份点表，靠占位符区分。 */
    @Test
    void readsEveryTypeAndSharesPointsBetweenDevices() throws Exception {
        for (String pump : List.of("Pump1", "Pump2")) {
            plc.folder(null, pump);
            plc.put(pump, "f", 21.2f);
            plc.put(pump, "d", 3.25);
            plc.put(pump, "i", (short) -7);
            plc.put(pump, "u", uint(4_000_000_000L));
            plc.put(pump, "ul", ulong("18446744073709551615"));
            plc.put(pump, "b", pump.equals("Pump2"));
            plc.put(pump, "t", "运行");
        }
        config("v1", server(NONE), String.join(",", point("f", "DOUBLE", NSU + "{id}.f"), point("d", "DOUBLE", NSU + "{id}.d"),
                point("i", "INT", NSU + "{id}.i"), point("u", "INT", NSU + "{id}.u"), point("ul", "DOUBLE", NSU + "{id}.ul"),
                point("b", "BOOL", NSU + "{id}.b"), point("t", "TEXT", NSU + "{id}.t"),
                "{\"property\":\"x\",\"propertyType\":\"DOUBLE\",\"node\":\"" + NSU + "{id}.i\",\"scale\":0.1,\"offset\":2}"),
                device("p1", "Pump1") + "," + device("p2", "Pump2"));
        await(() -> of("up/sub/login").size() == 2);
        assertThat(params("p1")).hasToString("{\"f\":21.2,\"d\":3.25,\"i\":-7,\"u\":4000000000,"
                + "\"ul\":18446744073709551615,\"b\":false,\"t\":\"运行\",\"x\":1.3}");
        assertThat(params("p2").path("b").asBoolean()).isTrue();
        assertThat(status().at("/servers/0/connected").asBoolean()).isTrue();
        assertThat(status().path("features")).hasToString("[\"modbus\",\"opcua\"]");
    }

    /** 坏质量带着旧值也不收；不存在的节点、类型不对各自说明原因，不影响其他测点。 */
    @Test
    void aBadPointOnlyAffectsItself() throws Exception {
        plc.folder(null, "P");
        plc.put("P", "good", 1);
        plc.put("P", "stale", 10.0, new StatusCode(StatusCodes.Bad_SensorFailure));
        plc.put("P", "unsure", 11.0, new StatusCode(StatusCodes.Uncertain_LastUsableValue));
        plc.put("P", "text", "abc");
        plc.put("P", "array", new Integer[]{1, 2});
        config("v1", server(NONE), String.join(",", point("good", "INT", NSU + "P.good"), point("stale", "DOUBLE", NSU + "P.stale"),
                point("unsure", "DOUBLE", NSU + "P.unsure"), point("text", "DOUBLE", NSU + "P.text"),
                point("array", "DOUBLE", NSU + "P.array"), point("missing", "DOUBLE", NSU + "P.nope"),
                point("wrongNs", "DOUBLE", "nsu=urn:other;s=a"), point("broken", "DOUBLE", "hello")), device("p1", ""));
        await(() -> !of("up/sub/login").isEmpty());
        assertThat(params("p1")).hasToString("{\"good\":1}");
        assertThat(status().at("/devices/0/pointErrors")).hasToString("{\"array\":\"TYPE_MISMATCH\",\"broken\":\"NODE_NOT_FOUND\","
                + "\"missing\":\"NODE_NOT_FOUND\",\"stale\":\"BAD_QUALITY\",\"text\":\"TYPE_MISMATCH\",\"unsure\":\"BAD_QUALITY\","
                + "\"wrongNs\":\"NODE_NOT_FOUND\"}");
    }

    /** 从没信任过任何一方，到双方信任、密码登录、读到数据；每一步都说得出差什么。 */
    @Test
    void secureConnectionsNeedTrustOnBothSides() throws Exception {
        plc.folder(null, "P");
        plc.put("P", "a", 5);
        JsonNode first = ask("opcuaTest", secure(null, "plc1"), "");
        assertThat(first.path("error").asText()).isEqualTo("SERVER_CERT_UNTRUSTED");
        assertThat(first.at("/serverCertificate/fingerprint").asText()).isEqualTo(plc.fingerprint());
        assertThat(first.at("/serverCertificate/subject").asText()).contains("Test PLC");
        assertThat(first.path("serverName").asText()).isEqualTo("Test PLC");

        JsonNode second = ask("opcuaTest", secure(plc.fingerprint(), "plc1"), "");
        assertThat(second.path("error").asText()).isEqualTo("NOT_TRUSTED_BY_SERVER");
        assertThat(second.at("/collectorCertificate/fingerprint").asText()).isEqualTo(identity.fingerprint());

        plc.trust(identity.certificate());
        assertThat(ask("opcuaTest", secure(plc.fingerprint(), "wrong"), "").path("error").asText()).isEqualTo("LOGIN_FAILED");
        assertThat(ask("opcuaTest", secure(plc.fingerprint(), "nobody"), "").path("error").asText()).isEqualTo("ACCOUNT_MISSING");
        assertThat(ask("opcuaTest", secure("00", "plc1"), "").path("error").asText()).isEqualTo("SERVER_CERT_CHANGED");
        assertThat(ask("opcuaTest", server("\"security\":\"SIGN\""), "").path("error").asText()).isEqualTo("SECURITY_UNSUPPORTED");
        assertThat(ask("opcuaTest", server(NONE + ",\"account\":\"plc1\""), "").path("error").asText()).isEqualTo("LOGIN_UNSUPPORTED");
        assertThat(ask("opcuaTest", secure(plc.fingerprint(), "plc1"), "").has("error")).isFalse();
        assertThat(ask("opcuaTest", secure(plc.fingerprint(), null), "").has("error")).isFalse();

        config("v1", secure(plc.fingerprint(), "plc1"), point("a", "INT", NSU + "P.a"), device("p1", ""));
        await(() -> !of("up/sub/login").isEmpty());
        assertThat(params("p1")).hasToString("{\"a\":5}");
        // 密码只留在本地：发给平台的内容和本地保存的配置里都没有
        assertThat(sent.toString()).doesNotContain("secret-1");
        assertThat(Files.readString(dir.resolve("config.json"))).doesNotContain("secret-1");
    }

    /** 服务器没了：它下面的设备离线；同一地址恢复后自动重连，数据接着来。 */
    @Test
    void reconnectsAfterTheServerComesBack() throws Exception {
        plc.folder(null, "P");
        plc.put("P", "a", 1);
        config("v1", server(NONE), point("a", "INT", NSU + "P.a"), device("p1", ""));
        await(() -> !of("up/sub/login").isEmpty());
        int port = plc.port;
        plc.close();
        await(() -> !of("up/sub/logout").isEmpty());
        assertThat(status().at("/devices/0/error").asText()).isIn("CONNECT_FAILED", "TIMEOUT");
        assertThat(status().at("/servers/0/connected").asBoolean()).isFalse();
        plc = new FakeOpcUaServer(port);
        // 命名空间编号与内容都可能变，靠地址仍能找到
        plc.folder(null, "P");
        plc.put("P", "a", 2);
        long end = System.currentTimeMillis() + 45_000;
        while (of("up/sub/login").size() < 2) {
            assertThat(System.currentTimeMillis()).as("reconnect").isLessThan(end);
            Thread.sleep(50);
        }
    }

    /** 浏览：逐层取，变量带当前值与类型，不列服务器自身的诊断；一层太多时分页。 */
    @Test
    void browsesOneLevelAtATime() throws Exception {
        plc.folder(null, "Line");
        plc.folder("Line", "Empty");
        plc.put("Line", "temp", 21.5f);
        for (int i = 0; i < 700; i++) {
            plc.put("Line", "v" + i, i);
        }
        JsonNode root = ask("opcuaBrowse", server(NONE), "");
        assertThat(root.path("nodes")).hasToString("[{\"node\":\"" + NSU + "Line\",\"name\":\"Line\",\"variable\":false,\"children\":true}]");
        JsonNode line = ask("opcuaBrowse", server(NONE), ",\"node\":\"" + NSU + "Line\"");
        assertThat(line.path("nodes")).hasSize(500);
        assertThat(line.path("more").asBoolean()).isTrue();
        assertThat(line.at("/nodes/0").toString()).contains("\"name\":\"Empty\"").contains("\"children\":false");
        assertThat(line.at("/nodes/1").toString()).contains("\"node\":\"" + NSU + "Line.temp\"", "\"raw\":\"21.5\"",
                "\"type\":\"Float\"", "\"children\":false", "\"sourceTime\":");
        JsonNode rest = ask("opcuaBrowse", server(NONE), ",\"node\":\"" + NSU + "Line\",\"offset\":500");
        assertThat(rest.path("nodes")).hasSize(202);
        assertThat(rest.path("more").asBoolean()).isFalse();
        assertThat(ask("opcuaBrowse", server(NONE), ",\"node\":\"" + NSU + "nope\"").path("error").asText())
                .isEqualTo("NODE_NOT_FOUND");
    }

    /** 试读：替换占位符，显示原值、换算后的值、质量与原因。 */
    @Test
    void testReadShowsRawValueAndQuality() throws Exception {
        plc.folder(null, "P1");
        plc.put("P1", "a", 231);
        plc.put("P1", "bad", 9.5, new StatusCode(StatusCodes.Bad_SensorFailure));
        JsonNode r = ask("opcuaRead", server(NONE), ",\"nodeKey\":\"P1\",\"points\":[{\"property\":\"a\",\"propertyType\":\"DOUBLE\","
                + "\"node\":\"" + NSU + "{id}.a\",\"scale\":0.1}," + point("bad", "DOUBLE", NSU + "{id}.bad") + "]");
        assertThat(r.at("/points/0/node").asText()).isEqualTo(NSU + "P1.a");
        assertThat(r.at("/points/0/raw").asText()).isEqualTo("231");
        assertThat(r.at("/points/0/value").decimalValue()).isEqualByComparingTo("23.1");
        assertThat(r.at("/points/1/raw").asText()).isEqualTo("9.5");
        assertThat(r.at("/points/1/quality").asText()).isEqualTo("Bad_SensorFailure");
        assertThat(r.at("/points/1/error").asText()).isEqualTo("BAD_QUALITY");
        assertThat(r.at("/points/1").has("value")).isFalse();
    }

    /** 证书只生成一次：换了的话现场要在每台 PLC 上重新信任。 */
    @Test
    void keepsItsCertificate() throws Exception {
        assertThat(ClientIdentity.loadOrCreate(dir, "gw-1").fingerprint()).isEqualTo(identity.fingerprint());
        assertThat(Files.size(dir.resolve("opcua/collector.der"))).isPositive();
    }
}
