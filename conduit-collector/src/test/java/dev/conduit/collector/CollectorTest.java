package dev.conduit.collector;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.collector.config.CollectorConfig.Framing;
import dev.conduit.collector.store.FileQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/** 采集程序从配置到上报的整个过程，对着真实 TCP 上的假设备。 */
class CollectorTest {

    @TempDir
    Path dir;
    private final List<Map.Entry<String, JsonNode>> sent = new CopyOnWriteArrayList<>();
    private volatile boolean linkUp = true;
    private FileQueue queue;
    private Collector collector;
    private FakeModbusServer plc;

    @BeforeEach
    void start() throws Exception {
        plc = new FakeModbusServer(Framing.TCP);
        open();
    }

    private void open() {
        queue = new FileQueue(dir.resolve("queue"), 1 << 20, Duration.ofDays(7));
        collector = new Collector((suffix, payload) -> {
            if (!linkUp) {
                return false;
            }
            try {
                sent.add(Map.entry(suffix, Collector.JSON.readTree(payload)));
            } catch (java.io.IOException e) {
                throw new AssertionError("not JSON", e);
            }
            return true;
        }, dir, queue, Collector.drivers(dir, "gw-1", Map.of()));
    }

    @AfterEach
    void stop() throws Exception {
        collector.close();
        queue.close();
        plc.close();
    }

    private void config(String version, int port, Framing framing, int unit, String points) {
        collector.onMessage("down/collector", ("""
                {"method":"config","version":"%s","products":[{"productKey":"pk","codec":"standard-json","points":[%s]}],
                 "devices":[{"deviceKey":"meter-1","productKey":"pk","host":"127.0.0.1","port":%d,"framing":"%s",
                 "unitId":%d,"intervalSeconds":1}]}""").formatted(version, points, port, framing, unit)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static String point(String id, int address, String type) {
        return "{\"property\":\"%s\",\"propertyType\":\"DOUBLE\",\"area\":\"HOLDING_REGISTER\",\"address\":%d,\"type\":\"%s\"}"
                .formatted(id, address, type);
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

    private void ack(JsonNode batch) {
        collector.onMessage("down/sub/ack", ("{\"id\":\"" + batch.path("id").asText() + "\"}")
                .getBytes(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @EnumSource(Framing.class)
    void readsReportsAndDeletesOnlyAfterTheAcknowledgment(Framing framing) throws Exception {
        try (FakeModbusServer device = new FakeModbusServer(framing)) {
            device.registers.putAll(Map.of(0, 0x41B8, 1, 0xCCCD, 3, 500));
            collector.onConnected();
            assertThat(of("up/collector").getFirst().path("method").asText()).isEqualTo("get");
            config("v1", device.port(), framing, 7, point("temp", 0, "FLOAT32") + "," + point("power", 3, "UINT16"));
            await(() -> !of("up/sub/login").isEmpty());

            long now = System.currentTimeMillis();
            assertThat(collector.send(now)).isTrue();
            JsonNode batch = of("up/sub/property").getFirst();
            assertThat(batch.at("/devices/0/deviceKey").asText()).isEqualTo("meter-1");
            assertThat(batch.at("/devices/0/params").toString()).isEqualTo("{\"temp\":23.1,\"power\":500}");
            // 没确认：不发下一批，超时后原样重发
            assertThat(collector.send(now + 1000)).isFalse();
            assertThat(collector.send(now + 31_000)).isTrue();
            assertThat(of("up/sub/property")).hasSize(2).containsOnly(batch);
            ack(batch);
            await(() -> queue.pendingBytes() > 0);
            collector.send(now + 32_000);
            assertThat(of("up/sub/property").getLast().path("id")).isNotEqualTo(batch.path("id"));
        }
    }

    /** 一个地址配错：只影响它自己，其余照常，并告诉平台是哪一个。 */
    @Test
    void aWrongAddressOnlyAffectsItself() throws Exception {
        plc.registers.put(0, 11);
        plc.missing.add(1);
        collector.onConnected();
        config("v1", plc.port(), Framing.TCP, 1, point("good", 0, "INT16") + "," + point("bad", 1, "INT16"));
        await(() -> !of("up/sub/login").isEmpty());
        collector.reportStatus(false);
        JsonNode status = of("up/collector").getLast();
        assertThat(status.at("/devices/0/online").asBoolean()).isTrue();
        assertThat(status.at("/devices/0/badPoints/0").asText()).isEqualTo("bad");
        assertThat(status.at("/devices/0/badPoints").size()).isOne();
        collector.send(System.currentTimeMillis());
        assertThat(of("up/sub/property").getFirst().at("/devices/0/params").toString()).isEqualTo("{\"good\":11}");
    }

    /** 拔掉设备：连续 3 次读不到才报离线，接回来报上线；期间不产生数据。 */
    @Test
    void reportsADeviceOfflineAfterThreeFailures() throws Exception {
        plc.registers.put(0, 1);
        collector.onConnected();
        config("v1", plc.port(), Framing.TCP, 1, point("a", 0, "INT16"));
        await(() -> collector.status("meter-1").online());
        int port = plc.port();
        config("v2", 1, Framing.TCP, 1, point("a", 0, "INT16"));
        await(() -> collector.status("meter-1").failures() >= 1);
        assertThat(of("up/sub/logout")).isEmpty();
        await(() -> !of("up/sub/logout").isEmpty());
        assertThat(collector.status("meter-1").failures()).isEqualTo(3);
        collector.reportStatus(false);
        assertThat(of("up/collector").getLast().at("/devices/0/error").asText()).isEqualTo("CONNECT_FAILED");
        config("v3", port, Framing.TCP, 1, point("a", 0, "INT16"));
        await(() -> of("up/sub/login").size() == 2);
    }

    /** 平台断开：照常采集到本地，恢复后按先后补齐；重启后也从上次的位置继续，并沿用本地保存的配置。 */
    @Test
    void keepsCollectingWhileThePlatformIsDown() throws Exception {
        plc.registers.put(0, 1);
        config("v1", plc.port(), Framing.TCP, 1, point("a", 0, "INT16"));
        await(() -> queue.pendingBytes() > 0);
        assertThat(collector.send(System.currentTimeMillis())).isFalse();
        collector.close();
        queue.close();
        Thread.sleep(50);

        open();
        assertThat(collector.version()).isEqualTo("v1");
        long before = queue.pendingBytes();
        await(() -> queue.pendingBytes() > before);
        collector.onConnected();
        collector.send(System.currentTimeMillis());
        JsonNode devices = of("up/sub/property").getFirst().path("devices");
        List<Long> times = new ArrayList<>();
        devices.forEach(d -> times.add(d.path("ts").asLong()));
        assertThat(times).hasSizeGreaterThanOrEqualTo(2).isSorted().doesNotHaveDuplicates();
    }

    @Test
    void ignoresAConfigurationItCannotUnderstand() throws Exception {
        plc.registers.put(0, 1);
        config("v1", plc.port(), Framing.TCP, 1, point("a", 0, "INT16"));
        config("v2", plc.port(), Framing.TCP, 1, point("a", 0, "FLOAT128"));
        assertThat(collector.version()).isEqualTo("v1");
    }

    /** 试读：与正在轮询的共用一条连接，返回原始字节、原始值与换算后的值；地址不对的单独说明。 */
    @Test
    void testReadSharesTheConnection() throws Exception {
        plc.registers.putAll(Map.of(0, 231, 5, 9));
        plc.missing.add(6);
        config("v1", plc.port(), Framing.TCP, 1, point("a", 0, "INT16"));
        await(() -> plc.requests.get() > 0);
        collector.onMessage("down/collector", ("""
                {"method":"read","id":"r1","device":{"host":"127.0.0.1","port":%d,"framing":"TCP","unitId":1},
                 "points":[{"property":"x","propertyType":"DOUBLE","area":"HOLDING_REGISTER","address":0,"type":"INT16","scale":0.1},
                 %s]}""").formatted(plc.port(), point("y", 6, "INT16")).getBytes(StandardCharsets.UTF_8));
        await(() -> !of("up/collector").isEmpty());
        JsonNode r = of("up/collector").getLast();
        assertThat(r.path("id").asText()).isEqualTo("r1");
        assertThat(r.path("points").toString()).isEqualTo("[{\"property\":\"x\",\"hex\":\"00 E7\",\"raw\":231,"
                + "\"value\":23.1},{\"property\":\"y\",\"error\":\"BAD_ADDRESS\"}]");
        assertThat(plc.connections.get()).isOne();
    }

    /** 一条线上有一台不回应：它自己超时，别的照常。 */
    @Test
    void aSilentDeviceDoesNotStopTheOthers() throws Exception {
        plc.registers.put(0, 1);
        plc.silentUnits.add(9);
        collector.onConnected();
        collector.onMessage("down/collector", ("""
                {"method":"config","version":"v","products":[{"productKey":"pk","codec":"flat-json","points":[%s]}],"devices":[
                {"deviceKey":"dead","productKey":"pk","host":"127.0.0.1","port":%d,"unitId":9,"intervalSeconds":1},
                {"deviceKey":"live","productKey":"pk","host":"127.0.0.1","port":%d,"unitId":1,"intervalSeconds":1}]}""")
                .formatted(point("a", 0, "INT16"), plc.port(), plc.port()).getBytes(StandardCharsets.UTF_8));
        await(() -> collector.status("live").online() && collector.status("dead").failures() >= 1);
        assertThat(collector.status("dead").error()).hasToString("TIMEOUT");
        collector.send(System.currentTimeMillis());
        // 扁平格式的产品：测点直接放在条目里
        assertThat(of("up/sub/property").getFirst().at("/devices/0/a").asInt()).isEqualTo(1);
    }
}
