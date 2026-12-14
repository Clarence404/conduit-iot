package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 网关模拟逻辑（不含 MQTT，V0.4-D spec 6、10）：连上先 login（每次重连都发），每批一条 up/sub/property（带批次 id、
 * 条目数 = 子设备数、按子设备产品的格式），收到 down/sub/ack 才删待确认、超时原样重发，经网关回执指令与影子，
 * 离线期间不产生、不重发。
 */
class GatewaySimulatorTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration ACK_TIMEOUT = Duration.ofSeconds(30);
    private static final String PREFIX = "conduit/gpk/gw-01/";

    /** 记录发出的每条报文（topic 与载荷）。 */
    private final List<Map.Entry<String, byte[]>> published = new ArrayList<>();

    private static SimulatedGateway.Child child(String key, PayloadFormat format) {
        Map<String, Object> reading = new LinkedHashMap<>();
        reading.put("Ua", 220.1);
        reading.put("EPimp", 1000.5);
        return new SimulatedGateway.Child(key, format, (ts, interval) -> new LinkedHashMap<>(reading), "三相电表（华东）",
                new DeviceOverrides());
    }

    private GatewaySimulator simulator(List<SimulatedGateway.Child> children, int maxPending) {
        SimulatedGateway gateway = new SimulatedGateway(new DeviceCredentials("gpk", "gw-01", "secret"), false,
                children);
        // 回执延迟在测试里立即执行
        return new GatewaySimulator(gateway, (topic, payload) -> published.add(Map.entry(topic, payload)),
                (task, delay) -> task.run(), ACK_TIMEOUT, maxPending);
    }

    private static JsonNode json(byte[] payload) {
        try {
            return JSON.readTree(payload);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private List<Map.Entry<String, byte[]>> on(String suffix) {
        return published.stream().filter(e -> e.getKey().equals(PREFIX + suffix)).toList();
    }

    @Test
    void loginForAllChildrenIsSentOnEveryConnect() {
        GatewaySimulator sim = simulator(List.of(child("m-1", PayloadFormat.STANDARD),
                child("m-2", PayloadFormat.STANDARD)), 10);

        sim.onConnected();
        sim.onConnected();

        List<Map.Entry<String, byte[]>> logins = on("up/sub/login");
        assertThat(logins).hasSize(2);
        JsonNode body = json(logins.getFirst().getValue());
        assertThat(body.get("devices").isArray()).isTrue();
        assertThat(body.get("devices")).extracting(JsonNode::asText).containsExactly("m-1", "m-2");
        // login 先于影子 get
        assertThat(published.getFirst().getKey()).isEqualTo(PREFIX + "up/sub/login");
        JsonNode get = json(on("up/sub/shadow").getFirst().getValue());
        assertThat(get.get("devices")).allSatisfy(e -> assertThat(e.get("method").asText()).isEqualTo("get"));
        assertThat(get.get("devices")).extracting(e -> e.get("deviceKey").asText()).containsExactly("m-1", "m-2");
    }

    @Test
    void batchCarriesAnIdAndOneEntryPerChildInEachProductFormat() {
        GatewaySimulator sim = simulator(List.of(child("m-1", PayloadFormat.STANDARD),
                child("m-2", PayloadFormat.FLAT), child("m-3", PayloadFormat.STANDARD)), 10);

        List<String> ids = sim.publishBatch(1_765_000_000_000L);

        assertThat(ids).hasSize(1);
        List<Map.Entry<String, byte[]>> batches = on("up/sub/property");
        assertThat(batches).hasSize(1);
        JsonNode body = json(batches.getFirst().getValue());
        assertThat(body.get("id").asText()).isEqualTo(ids.getFirst()).isNotEmpty();
        assertThat(body.get("id").asText().length()).isLessThanOrEqualTo(128);
        JsonNode devices = body.get("devices");
        assertThat(devices).hasSize(3);
        assertThat(devices).extracting(e -> e.get("deviceKey").asText()).containsExactly("m-1", "m-2", "m-3");
        assertThat(devices).allSatisfy(e -> {
            assertThat(e.get("ts").asLong()).isEqualTo(1_765_000_000_000L);
            assertThat(e.has("id")).isFalse();
        });
        assertThat(devices.get(0).get("params").get("Ua").asDouble()).isEqualTo(220.1);
        assertThat(devices.get(1).has("params")).isFalse();
        assertThat(devices.get(1).get("EPimp").asDouble()).isEqualTo(1000.5);
    }

    @Test
    void consecutiveBatchesUseDistinctIdsAndIncreasingTs() {
        GatewaySimulator sim = simulator(List.of(child("m-1", PayloadFormat.STANDARD)), 10);

        String first = sim.publishBatch(1000).getFirst();
        String second = sim.publishBatch(1000).getFirst();

        assertThat(second).isNotEqualTo(first);
        List<Map.Entry<String, byte[]>> batches = on("up/sub/property");
        assertThat(json(batches.get(1).getValue()).get("devices").get(0).get("ts").asLong())
                .isGreaterThan(json(batches.get(0).getValue()).get("devices").get(0).get("ts").asLong());
    }

    @Test
    void moreThan200ChildrenAreSplitIntoSeveralBatches() {
        GatewaySimulator sim = simulator(IntStream.rangeClosed(1, 250)
                .mapToObj(i -> child("m-" + i, PayloadFormat.STANDARD)).toList(), 10);

        assertThat(sim.publishBatch(1000)).hasSize(2);

        List<Map.Entry<String, byte[]>> batches = on("up/sub/property");
        assertThat(batches).extracting(e -> json(e.getValue()).get("devices").size()).containsExactly(200, 50);
        assertThat(batches).allSatisfy(e -> assertThat(e.getValue().length).isLessThanOrEqualTo(256 * 1024));
        assertThat(sim.pending()).isEqualTo(2);
    }

    @Test
    void batchStaysPendingUntilAckedAndIsResentUnchangedOnTimeout() {
        GatewaySimulator sim = simulator(List.of(child("m-1", PayloadFormat.STANDARD)), 10);
        String id = sim.publishBatch(10_000).getFirst();
        byte[] original = on("up/sub/property").getFirst().getValue();
        assertThat(sim.pending()).isEqualTo(1);

        assertThat(sim.resendExpired(10_000 + ACK_TIMEOUT.toMillis() - 1)).isZero();
        assertThat(sim.resendExpired(10_000 + ACK_TIMEOUT.toMillis())).isEqualTo(1);

        List<Map.Entry<String, byte[]>> batches = on("up/sub/property");
        assertThat(batches).hasSize(2);
        assertThat(batches.get(1).getValue()).isEqualTo(original);

        sim.onMessage(PREFIX + "down/sub/ack",
                ("{\"id\":\"" + id + "\",\"ts\":1}").getBytes(StandardCharsets.UTF_8));
        assertThat(sim.pending()).isZero();
        assertThat(sim.resendExpired(10_000 + 10 * ACK_TIMEOUT.toMillis())).isZero();
    }

    @Test
    void fullPendingQueuePausesNewBatches() {
        GatewaySimulator sim = simulator(List.of(child("m-1", PayloadFormat.STANDARD)), 1);

        assertThat(sim.publishBatch(1000)).hasSize(1);
        assertThat(sim.publishBatch(2000)).isEmpty();
        assertThat(on("up/sub/property")).hasSize(1);
    }

    @Test
    void offlineGatewayNeitherReportsNorResends() {
        GatewaySimulator sim = simulator(List.of(child("m-1", PayloadFormat.STANDARD)), 10);
        sim.publishBatch(1000);
        sim.setOffline(true);

        assertThat(sim.publishBatch(2000)).isEmpty();
        assertThat(sim.resendExpired(1000 + 10 * ACK_TIMEOUT.toMillis())).isZero();

        sim.setOffline(false);
        assertThat(sim.resendExpired(1000 + 10 * ACK_TIMEOUT.toMillis())).isEqualTo(1);
    }

    @Test
    void serviceToAChildIsRepliedThroughTheGatewayWithItsDeviceKey() {
        GatewaySimulator sim = simulator(List.of(child("m-1", PayloadFormat.STANDARD),
                child("m-2", PayloadFormat.STANDARD)), 10);
        String command = """
                {"id":"c-1","service":"selfTest","params":{},"ts":1,"expiresAt":%d,"deviceKey":"m-2"}
                """.formatted(System.currentTimeMillis() + 60_000);

        sim.onMessage(PREFIX + "down/sub/service", command.getBytes(StandardCharsets.UTF_8));
        // 重复下发（同一 id）回同一回执，不再执行
        sim.onMessage(PREFIX + "down/sub/service", command.getBytes(StandardCharsets.UTF_8));

        List<Map.Entry<String, byte[]>> replies = on("up/sub/reply");
        assertThat(replies).hasSize(2);
        JsonNode entries = json(replies.getFirst().getValue()).get("devices");
        assertThat(entries).hasSize(1);
        JsonNode reply = entries.get(0);
        assertThat(reply.get("deviceKey").asText()).isEqualTo("m-2");
        assertThat(reply.get("id").asText()).isEqualTo("c-1");
        assertThat(reply.get("code").asInt()).isEqualTo(2);
        assertThat(replies.get(1).getValue()).isEqualTo(replies.getFirst().getValue());
    }

    @Test
    void commandsForUnknownChildrenOrMalformedPayloadsAreIgnored() {
        GatewaySimulator sim = simulator(List.of(child("m-1", PayloadFormat.STANDARD)), 10);

        sim.onMessage(PREFIX + "down/sub/service",
                "{\"id\":\"c-1\",\"service\":\"selfTest\",\"deviceKey\":\"other\"}".getBytes(StandardCharsets.UTF_8));
        sim.onMessage(PREFIX + "down/sub/service", "not json".getBytes(StandardCharsets.UTF_8));
        sim.onMessage(PREFIX + "down/sub/shadow", "{\"version\":1,\"desired\":{}}".getBytes(StandardCharsets.UTF_8));

        assertThat(published).isEmpty();
    }

    @Test
    void shadowToAChildIsAcknowledgedThroughTheGateway() {
        GatewaySimulator sim = simulator(List.of(child("m-1", PayloadFormat.STANDARD)), 10);

        sim.onMessage(PREFIX + "down/sub/shadow",
                "{\"version\":3,\"desired\":{},\"ts\":1,\"deviceKey\":\"m-1\"}".getBytes(StandardCharsets.UTF_8));

        JsonNode entry = json(on("up/sub/shadow").getFirst().getValue()).get("devices").get(0);
        assertThat(entry.get("deviceKey").asText()).isEqualTo("m-1");
        assertThat(entry.get("method").asText()).isEqualTo("ack");
        assertThat(entry.get("version").asLong()).isEqualTo(3);
        assertThat(entry.get("code").asInt()).isZero();
    }

    @Test
    void aGatewayWithoutChildrenSendsNothing() {
        GatewaySimulator sim = simulator(List.of(), 10);

        sim.onConnected();

        assertThat(sim.publishBatch(1000)).isEmpty();
        assertThat(published).isEmpty();
    }
}
