package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.command.DownlinkCodec;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.pipeline.PipelineProperties;
import dev.conduit.server.pipeline.PipelineRunner;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 设备影子上行全链路（V0.4-A2 spec 4.2、6.2 第 2、3 条、6.3）：经真实上行总线与流水线处理 {@code up/shadow} 报文与上线事件，
 * 改写 PostgreSQL 中的影子行、写下行流。覆盖：确认推进版本、拒绝记录属性与原因、确认版本超前进死信、get 下发当前文档 /
 * 无影子时下发 version 0、上线触发补发（已确认与已拒绝不发）、下行流写失败不影响在线状态与 ACK、同批遥测照常入库。
 * 测试期间停掉重发清扫的后台线程，避免它在断言之间另行下发。
 */
class ShadowUplinkIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    MessageBus bus;

    @Autowired
    PipelineRunner runner;

    @Autowired
    PipelineProperties pipelineProps;

    @Autowired
    PresenceStore presence;

    @Autowired
    LatestValueStore latest;

    @Autowired
    DownlinkBusProperties downProps;

    @Autowired
    ShadowResendSweeper sweeper;

    @Autowired
    ShadowStore store;

    @Autowired
    ShadowPublisher publisher;

    TestDevice device;

    @BeforeEach
    void setUp() {
        sweeper.stop();
        device = createDevice(defaultTenantId(), "ENABLED");
        insertProperty(device.productKey(), "powerLimit", "有功限值", "INT", "%", 0.0, 100.0, null, null);
        insertProperty(device.productKey(), "temp", "温度", "DOUBLE", "℃", null, null, 1, null);
        jdbc.update("update product_property set writable = true where identifier = 'powerLimit' "
                + "and product_id = (select id from product where product_key = ?)", device.productKey());
        drainPending();
    }

    @AfterEach
    void restartSweeper() {
        sweeper.start();
    }

    private void drainPending() {
        while (runner.claimOnce() > 0) {
            // keep draining
        }
        while (runner.pollOnce() > 0) {
            // keep draining
        }
    }

    private void process() {
        while (runner.pollOnce() > 0) {
            // 处理完本测试发布的全部消息
        }
    }

    private long deviceId(TestDevice d) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
    }

    /** 直接写库造一行影子：期望 powerLimit = value，当前版本 version、已确认 acked。 */
    private long shadowRow(TestDevice d, long version, long acked, int value) {
        long id = deviceId(d);
        String desired = "{\"powerLimit\":{\"value\":%d,\"updatedAt\":1,\"updatedBy\":\"admin\",\"version\":%d}}"
                .formatted(value, version);
        jdbc.update("insert into device_shadow (tenant_id, device_id, desired, version, acked_version) "
                + "values (?, ?, cast(? as jsonb), ?, ?)", d.tenantId(), id, desired, version, acked);
        return id;
    }

    private Map<String, Object> row(TestDevice d) {
        return jdbc.queryForMap("select version, acked_version, rejected_version, reject_code, reject_message, "
                + "reject_property, last_sent_version, send_attempts from device_shadow where device_id = ?", deviceId(d));
    }

    private String publishShadow(TestDevice d, String json) {
        return bus.publish(new RawMessage(d.productKey(), d.deviceKey(), MessageType.SHADOW,
                json.getBytes(StandardCharsets.UTF_8), System.currentTimeMillis(), Map.of()));
    }

    private String publishConnected(TestDevice d, long at) {
        return bus.publish(new RawMessage(null, d.deviceKey(), MessageType.PRESENCE_CONNECTED,
                "{\"clientid\":\"%s\",\"ipaddress\":\"10.1.2.3\",\"connected_at\":%d}".formatted(d.deviceKey(), at)
                        .getBytes(StandardCharsets.UTF_8), at, Map.of()));
    }

    private List<DownlinkCommand> downlinkFor(String deviceKey) {
        if (!Boolean.TRUE.equals(redis.hasKey(downProps.streamKey()))) {
            return List.of();
        }
        return redis.opsForStream().range(downProps.streamKey(), Range.unbounded()).stream()
                .map(r -> {
                    Map<String, String> fields = new LinkedHashMap<>();
                    r.getValue().forEach((k, v) -> fields.put(String.valueOf(k), String.valueOf(v)));
                    return DownlinkCodec.fromFields(fields);
                })
                .filter(c -> c.deviceKey().equals(deviceKey)).toList();
    }

    private Optional<String> deadReason(String originalId) {
        return redis.opsForStream().range("test:dead", Range.unbounded()).stream()
                .filter(r -> originalId.equals(r.getValue().get("originalId")))
                .map(MapRecord::getValue)
                .map(v -> (String) v.get("reason"))
                .findFirst();
    }

    private long pendingCount() {
        return redis.opsForStream().pending("test:up", pipelineProps.group()).getTotalPendingMessages();
    }

    @Test
    void ackAdvancesVersion() {
        shadowRow(device, 3, 0, 60);

        publishShadow(device, "{\"method\":\"ack\",\"version\":2,\"code\":0}");
        process();
        assertThat(row(device).get("acked_version")).isEqualTo(2L);

        publishShadow(device, "{\"method\":\"ack\",\"version\":3,\"code\":0,\"message\":\"ok\"}");
        // 旧版本晚到不回退
        publishShadow(device, "{\"method\":\"ack\",\"version\":1,\"code\":0}");
        process();
        assertThat(row(device).get("acked_version")).isEqualTo(3L);
        assertThat(pendingCount()).isZero();
    }

    @Test
    void rejectRecordsPropertyAndMessage() {
        shadowRow(device, 2, 1, 120);

        publishShadow(device, "{\"method\":\"ack\",\"version\":2,\"code\":7,\"message\":\"超出设备能力\","
                + "\"property\":\"powerLimit\"}");
        process();

        Map<String, Object> r = row(device);
        assertThat(r.get("acked_version")).isEqualTo(1L);
        assertThat(r.get("rejected_version")).isEqualTo(2L);
        assertThat(r.get("reject_code")).isEqualTo(7);
        assertThat(r.get("reject_message")).isEqualTo("超出设备能力");
        assertThat(r.get("reject_property")).isEqualTo("powerLimit");
        assertThat(pendingCount()).isZero();
    }

    @Test
    void ackAboveCurrentVersionIsDeadLettered() {
        shadowRow(device, 2, 0, 60);
        Map<String, Object> before = row(device);

        String id = publishShadow(device, "{\"method\":\"ack\",\"version\":3,\"code\":0}");
        String bad = publishShadow(device, "{\"method\":\"set\"}");
        process();

        assertThat(deadReason(id)).contains("INVALID_SHADOW");
        assertThat(deadReason(bad)).contains("INVALID_SHADOW");
        assertThat(row(device)).isEqualTo(before);
        assertThat(pendingCount()).isZero();
    }

    @Test
    void getPublishesCurrentDocument() throws Exception {
        // 已确认的设备 get 时也下发（强制，不受退避与确认限制）
        shadowRow(device, 2, 2, 60);

        publishShadow(device, "{\"method\":\"get\"}");
        process();

        List<DownlinkCommand> down = downlinkFor(device.deviceKey());
        assertThat(down).hasSize(1);
        DownlinkCommand c = down.getFirst();
        assertThat(c.kind()).isEqualTo(DownlinkCommand.Kind.SHADOW);
        assertThat(c.topic()).isEqualTo("down/shadow");
        assertThat(c.productKey()).isEqualTo(device.productKey());
        JsonNode doc = JSON.readTree(c.payload());
        assertThat(doc.get("version").asLong()).isEqualTo(2);
        assertThat(doc.get("desired")).isEqualTo(JSON.readTree("{\"powerLimit\":60}"));
        assertThat(row(device).get("last_sent_version")).isEqualTo(2L);
        assertThat(pendingCount()).isZero();
    }

    @Test
    void getWithoutShadowPublishesVersionZero() throws Exception {
        publishShadow(device, "{\"method\":\"get\"}");
        process();

        List<DownlinkCommand> down = downlinkFor(device.deviceKey());
        assertThat(down).hasSize(1);
        JsonNode doc = JSON.readTree(down.getFirst().payload());
        assertThat(doc.get("version").asLong()).isZero();
        assertThat(doc.get("desired").isEmpty()).isTrue();
        // 不建影子行
        assertThat(jdbc.queryForObject("select count(*) from device_shadow where device_id = ?", Integer.class,
                deviceId(device))).isZero();
    }

    @Test
    void repeatedGetIsThrottledPerDevice() {
        // 同一版本 5 秒（get-min-interval）内已下发：第二次 get 不再下发；间隔过后照常下发
        shadowRow(device, 2, 2, 60);

        publishShadow(device, "{\"method\":\"get\"}");
        process();
        publishShadow(device, "{\"method\":\"get\"}");
        process();
        assertThat(downlinkFor(device.deviceKey())).hasSize(1);
        assertThat(row(device).get("send_attempts")).isEqualTo(1);
        assertThat(pendingCount()).isZero();

        jdbc.update("update device_shadow set last_sent_at = last_sent_at - interval '6 seconds' where device_id = ?",
                deviceId(device));
        publishShadow(device, "{\"method\":\"get\"}");
        process();
        assertThat(downlinkFor(device.deviceKey())).hasSize(2);
        assertThat(row(device).get("send_attempts")).isEqualTo(2);
    }

    @Test
    void getWithoutShadowSendsNothingWhenProductHasNoWritableProperty() {
        TestDevice readOnly = createDevice(defaultTenantId(), "ENABLED");
        insertProperty(readOnly.productKey(), "temp", "温度", "DOUBLE", "℃", null, null, 1, null);

        publishShadow(readOnly, "{\"method\":\"get\"}");
        process();

        assertThat(downlinkFor(readOnly.deviceKey())).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from device_shadow where device_id = ?", Integer.class,
                deviceId(readOnly))).isZero();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void connectAndGetInSameBatchSendOnce() {
        shadowRow(device, 1, 0, 60);
        publishConnected(device, System.currentTimeMillis());
        publishShadow(device, "{\"method\":\"get\"}");

        assertThat(runner.pollOnce()).isEqualTo(2);

        assertThat(downlinkFor(device.deviceKey())).hasSize(1);
        assertThat(row(device).get("send_attempts")).isEqualTo(1);
    }

    @Test
    void connectedEventTriggersPublishWhenUnacked() throws Exception {
        TestDevice acked = createDevice(defaultTenantId(), "ENABLED");
        TestDevice rejected = createDevice(defaultTenantId(), "ENABLED");
        TestDevice none = createDevice(defaultTenantId(), "ENABLED");
        shadowRow(device, 1, 0, 60);
        shadowRow(acked, 2, 2, 60);
        shadowRow(rejected, 2, 1, 60);
        jdbc.update("update device_shadow set rejected_version = 2, reject_code = 1 where device_id = ?",
                deviceId(rejected));
        long now = System.currentTimeMillis();

        for (TestDevice d : List.of(device, acked, rejected, none)) {
            publishConnected(d, now);
        }
        process();

        List<DownlinkCommand> down = downlinkFor(device.deviceKey());
        assertThat(down).hasSize(1);
        assertThat(JSON.readTree(down.getFirst().payload()).get("version").asLong()).isEqualTo(1);
        assertThat(row(device).get("send_attempts")).isEqualTo(1);
        assertThat(downlinkFor(acked.deviceKey())).isEmpty();
        assertThat(downlinkFor(rejected.deviceKey())).isEmpty();
        assertThat(downlinkFor(none.deviceKey())).isEmpty();
        assertThat(presence.get(device.deviceKey())).map(Presence::online).contains(true);

        // 很快又上线一次：上线触发不看退避（spec 6.2 第 2 条），再发一次，次数 2
        publishConnected(device, now + 1);
        process();
        assertThat(downlinkFor(device.deviceKey())).hasSize(2);
        assertThat(row(device).get("send_attempts")).isEqualTo(2);
        assertThat(pendingCount()).isZero();
    }

    @Test
    void reconnectAfterLostSweeperSendIsNotHeldByBackoff() {
        // 清扫刚对「看似在线」的设备发了第 6 次（退避已到 10 分钟）且丢失；设备真正重连时立即补发
        shadowRow(device, 3, 2, 60);
        jdbc.update("update device_shadow set last_sent_version = 3, last_sent_at = now() - interval '2 seconds', "
                + "send_attempts = 6 where device_id = ?", deviceId(device));

        publishConnected(device, System.currentTimeMillis());
        process();

        List<DownlinkCommand> down = downlinkFor(device.deviceKey());
        assertThat(down).hasSize(1);
        assertThat(row(device).get("send_attempts")).isEqualTo(7);
    }

    @Test
    void concurrentConnectedEventsSendOnce() {
        // 同一批里同一设备的两条上线事件按设备去重；两个实例并发的情形由 markSent 比较读到的 last_sent_at 保证（见 ShadowPublisherTest）
        shadowRow(device, 1, 0, 60);
        long now = System.currentTimeMillis();
        publishConnected(device, now);
        publishConnected(device, now + 1);

        assertThat(runner.pollOnce()).isEqualTo(2);

        assertThat(downlinkFor(device.deviceKey())).hasSize(1);
    }

    @Test
    void concurrentReconnectClaimsFromTheSameReadSendOnce() throws Exception {
        // 两个实例各自读到同一行（同一版本、退避内）后同时以 RECONNECT 下发：只有一个认领成功
        long id = shadowRow(device, 2, 1, 60);
        jdbc.update("update device_shadow set last_sent_version = 2, last_sent_at = now() - interval '3 seconds', "
                + "send_attempts = 1 where device_id = ?", id);
        DeviceShadow read = TenantContext.callAs(device.tenantId(), () -> store.find(id)).orElseThrow();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<Boolean>> results = new java.util.ArrayList<>();
            for (int i = 0; i < 2; i++) {
                long offset = i;
                results.add(pool.submit(() -> {
                    go.await();
                    return TenantContext.callAs(device.tenantId(), () -> publisher.publish(read,
                            device.productKey(), device.deviceKey(), Map.of(), java.time.Instant.now().plusMillis(offset),
                            ShadowPublisher.Mode.RECONNECT));
                }));
            }
            go.countDown();
            int sent = 0;
            for (var f : results) {
                sent += f.get() ? 1 : 0;
            }
            assertThat(sent).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(downlinkFor(device.deviceKey())).hasSize(1);
        assertThat(row(device).get("send_attempts")).isEqualTo(2);
    }

    @Test
    void presenceTriggerFailureDoesNotBlockPresence() {
        shadowRow(device, 1, 0, 60);
        String key = downProps.streamKey();
        String backup = key + ":it-backup";
        boolean hadStream = Boolean.TRUE.equals(redis.hasKey(key));
        if (hadStream) {
            redis.rename(key, backup);
        }
        // 把下行流的键换成字符串：XADD 报 WRONGTYPE，模拟写下行流失败
        redis.opsForValue().set(key, "broken");
        try {
            String id = publishConnected(device, System.currentTimeMillis());
            process();

            assertThat(presence.get(device.deviceKey())).map(Presence::online).contains(true);
            assertThat(deadReason(id)).isEmpty();
            assertThat(pendingCount()).isZero();
        } finally {
            redis.delete(key);
            if (hadStream) {
                redis.rename(backup, key);
            }
        }
    }

    @Test
    void telemetryInSameBatchIsWrittenFirst() {
        shadowRow(device, 1, 0, 60);
        long ts = System.currentTimeMillis();
        bus.publish(new RawMessage(device.productKey(), device.deviceKey(), MessageType.PROPERTY,
                "{\"ts\":%d,\"params\":{\"temp\":21.5}}".formatted(ts).getBytes(StandardCharsets.UTF_8), ts,
                Map.of()));
        publishShadow(device, "{\"method\":\"ack\",\"version\":1,\"code\":0}");

        assertThat(runner.pollOnce()).isEqualTo(2);

        assertThat(latest.get(device.deviceKey())).containsKey("temp");
        assertThat(row(device).get("acked_version")).isEqualTo(1L);
        assertThat(pendingCount()).isZero();
    }
}
