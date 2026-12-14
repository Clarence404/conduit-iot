package dev.conduit.server.pipeline;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.InfluxClient;
import dev.conduit.server.telemetry.LatestValue;
import dev.conduit.server.telemetry.LatestValueStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static dev.conduit.server.support.InfluxTestSupport.awaitCount;
import static dev.conduit.server.support.InfluxTestSupport.count;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 流水线对经网关拆分的子设备消息的绑定校验（V0.4-D spec 6.3 / 7）：绑定的子设备按子设备 Key 入库、来源 gateway:{gwDk}；
 * 未绑定 / 绑到别的网关 / 网关停用逐条进死信 SUB_DEVICE_NOT_BOUND；改绑经接口提交后立即生效；解绑后旧网关的下线仍生效；
 * 直连消息不受影响。
 */
class GatewayPipelineIT extends IntegrationTestBase {

    @Autowired
    MessageBus bus;

    @Autowired
    PipelineRunner runner;

    @Autowired
    LatestValueStore latest;

    @Autowired
    PresenceStore presence;

    @Autowired
    InfluxClient influx;

    @Autowired
    DeviceIdentityCache identityCache;

    TestDevice gwA;
    TestDevice gwB;
    TestDevice m1;
    TestDevice m2;
    long now;

    @BeforeEach
    void setUp() {
        long tenant = defaultTenantId();
        gwA = gateway(tenant);
        gwB = gateway(tenant);
        m1 = createDevice(tenant, "ENABLED");
        m2 = createDevice(tenant, "ENABLED");
        bindByJdbc(m1, gwA);
        now = System.currentTimeMillis();
        while (runner.claimOnce() > 0) {
            // drain
        }
        while (runner.pollOnce() > 0) {
            // drain
        }
    }

    private TestDevice gateway(long tenant) {
        TestDevice gw = createDevice(tenant, "ENABLED");
        jdbc.update("update product set node_type = 'GATEWAY' where product_key = ?", gw.productKey());
        return gw;
    }

    private void bindByJdbc(TestDevice child, TestDevice gw) {
        jdbc.update("update device set gateway_device_id = (select id from device where device_key = ?) "
                + "where device_key = ?", gw.deviceKey(), child.deviceKey());
        identityCache.evict(child.deviceKey());
    }

    /** 模拟 transport 拆出的一条子设备消息：productKey 为空，带 gateway / gatewayProductKey / topic 属性。 */
    private String publishVia(TestDevice gw, String childKey, MessageType type, String payload) {
        return bus.publish(new RawMessage(null, childKey, type, payload.getBytes(StandardCharsets.UTF_8), now,
                Map.of("gateway", gw.deviceKey(), "gatewayProductKey", gw.productKey(),
                        "topic", "conduit/" + gw.productKey() + "/" + gw.deviceKey() + "/up/sub/property")));
    }

    private String property(TestDevice gw, String childKey, double ua) {
        return publishVia(gw, childKey, MessageType.PROPERTY, "{\"ts\":%d,\"params\":{\"Ua\":%s}}".formatted(now, ua));
    }

    private Optional<String> deadReason(String originalId) {
        return redis.opsForStream().range("test:dead", Range.unbounded()).stream()
                .filter(r -> originalId.equals(r.getValue().get("originalId")))
                .map(r -> (String) r.getValue().get("reason"))
                .findFirst();
    }

    private void apiSubDevices(TestDevice gw, String path, TestDevice child) throws Exception {
        mvc.perform(post("/api/v1/devices/{g}/sub-devices" + path, gw.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, bearer(loginAsAdmin()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceKeys\":[\"" + child.deviceKey() + "\"]}"))
                .andExpect(status().isOk());
    }

    @Test
    void boundChildIngested() {
        property(gwA, m1.deviceKey(), 220.5);

        assertThat(runner.pollOnce()).isEqualTo(1);

        awaitCount(influx, m1.deviceKey(), "Ua", 1);
        assertThat(latest.get(m1.deviceKey())).containsEntry("Ua", new LatestValue(220.5, now));
        assertThat(presence.get(m1.deviceKey())).map(Presence::via).contains("gateway:" + gwA.deviceKey());
        assertThat(presence.get(m1.deviceKey())).map(Presence::online).contains(true);
        assertThat(runner.claimOnce()).isZero();
    }

    @Test
    void unboundChildDeadLettered() {
        String id = property(gwA, m2.deviceKey(), 1);

        runner.pollOnce();

        assertThat(deadReason(id)).contains("SUB_DEVICE_NOT_BOUND");
        assertThat(count(influx, m2.deviceKey(), "Ua")).isZero();
        assertThat(presence.get(m2.deviceKey())).isEmpty();
    }

    @Test
    void mixedBatchOnlyUnboundDeadLettered() {
        String ok = property(gwA, m1.deviceKey(), 1);
        String unbound = property(gwA, m2.deviceKey(), 2);
        String ghost = property(gwA, unique("ghost"), 3);
        String wrongGw = property(gwB, m1.deviceKey(), 4);

        assertThat(runner.pollOnce()).isEqualTo(4);

        assertThat(deadReason(ok)).isEmpty();
        assertThat(deadReason(unbound)).contains("SUB_DEVICE_NOT_BOUND");
        assertThat(deadReason(ghost)).contains("SUB_DEVICE_NOT_BOUND");
        assertThat(deadReason(wrongGw)).contains("SUB_DEVICE_NOT_BOUND");
        awaitCount(influx, m1.deviceKey(), "Ua", 1);
        assertThat(latest.get(m1.deviceKey())).containsEntry("Ua", new LatestValue(1.0, now));
        assertThat(runner.claimOnce()).isZero();
    }

    @Test
    void disabledGatewayRejectsAll() {
        jdbc.update("update device set status = 'DISABLED' where device_key = ?", gwA.deviceKey());
        identityCache.evict(gwA.deviceKey());

        String data = property(gwA, m1.deviceKey(), 1);
        String login = publishVia(gwA, m1.deviceKey(), MessageType.PRESENCE_CONNECTED, "");

        runner.pollOnce();

        assertThat(deadReason(data)).contains("SUB_DEVICE_NOT_BOUND");
        assertThat(deadReason(login)).contains("SUB_DEVICE_NOT_BOUND");
        assertThat(presence.get(m1.deviceKey())).isEmpty();
    }

    @Test
    void rebindTakesEffectImmediately() throws Exception {
        property(gwA, m1.deviceKey(), 1);
        runner.pollOnce();
        awaitCount(influx, m1.deviceKey(), "Ua", 1);

        // 经接口改绑（提交后清子设备身份缓存）：旧网关立即失去代理权，新网关立即可用
        apiSubDevices(gwA, "/unbind", m1);
        apiSubDevices(gwB, "", m1);
        while (runner.pollOnce() > 0) {
            // 解绑写出的下线等消息
        }
        now += 1000;
        String viaOld = property(gwA, m1.deviceKey(), 2);
        String viaNew = property(gwB, m1.deviceKey(), 3);

        runner.pollOnce();

        assertThat(deadReason(viaOld)).contains("SUB_DEVICE_NOT_BOUND");
        assertThat(deadReason(viaNew)).isEmpty();
        awaitCount(influx, m1.deviceKey(), "Ua", 2);
        assertThat(latest.get(m1.deviceKey())).containsEntry("Ua", new LatestValue(3.0, now));
    }

    @Test
    void loginAndLogoutViaGateway() {
        publishVia(gwA, m1.deviceKey(), MessageType.PRESENCE_CONNECTED, "");
        runner.pollOnce();
        Presence p = presence.get(m1.deviceKey()).orElseThrow();
        assertThat(p.online()).isTrue();
        // 网关来源的上线时间取平台接收时间
        assertThat(p.since()).isEqualTo(now);
        assertThat(p.via()).isEqualTo("gateway:" + gwA.deviceKey());

        now += 1000;
        publishVia(gwA, m1.deviceKey(), MessageType.PRESENCE_DISCONNECTED, "");
        runner.pollOnce();
        assertThat(presence.get(m1.deviceKey())).map(Presence::online).contains(false);
    }

    @Test
    void logoutFromOldGatewayAcceptedAfterUnbind() throws Exception {
        publishVia(gwA, m1.deviceKey(), MessageType.PRESENCE_CONNECTED, "");
        runner.pollOnce();
        assertThat(presence.get(m1.deviceKey())).map(Presence::online).contains(true);

        apiSubDevices(gwA, "/unbind", m1);
        now += 1000;
        String logout = publishVia(gwA, m1.deviceKey(), MessageType.PRESENCE_DISCONNECTED, "");
        while (runner.pollOnce() > 0) {
            // drain
        }

        assertThat(deadReason(logout)).isEmpty();
        assertThat(presence.get(m1.deviceKey())).map(Presence::online).contains(false);
    }

    @Test
    void directMessagesUnchanged() {
        // 绑定期间子设备也可以直连上报；直连消息不做绑定校验
        bus.publish(new RawMessage(m1.productKey(), m1.deviceKey(), MessageType.PROPERTY,
                "{\"ts\":%d,\"params\":{\"Ua\":9}}".formatted(now).getBytes(StandardCharsets.UTF_8), now, Map.of()));
        bus.publish(new RawMessage(m2.productKey(), m2.deviceKey(), MessageType.PROPERTY,
                "{\"ts\":%d,\"params\":{\"Ua\":8}}".formatted(now).getBytes(StandardCharsets.UTF_8), now, Map.of()));

        assertThat(runner.pollOnce()).isEqualTo(2);

        awaitCount(influx, m1.deviceKey(), "Ua", 1);
        awaitCount(influx, m2.deviceKey(), "Ua", 1);
        assertThat(presence.get(m1.deviceKey())).map(Presence::via).contains(PresenceStore.VIA_DIRECT);
        assertThat(presence.get(m2.deviceKey())).map(Presence::via).contains(PresenceStore.VIA_DIRECT);
    }
}
