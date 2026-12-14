package dev.conduit.server.device.gateway;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.pipeline.PipelineRunner;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 网关掉线级联与解绑下线（V0.4-D spec 7）：网关的 EMQX 断开事件生效后，为它的每台子设备写一条下线到子设备所在的流，
 * 只有经该网关在线的子设备离线；网关快速重连后子设备重新 login，迟到的级联因 since 更早被拒；重投的断开再次级联是幂等的，
 * 不生效的（网关已重连后才处理到的）断开照样级联，没重新 login 的子设备随之离线；只有代理过子设备的网关进网关 Key 集合；
 * 解绑与删除网关后写出来源为旧网关的下线，旧网关随即失去代理权；停用 / 退役网关同样写出下线（绑定保留，终审 I2）。
 */
class GatewayCascadeIT extends IntegrationTestBase {

    private static final String STREAM = "test:up";

    @Autowired
    MessageBus bus;

    @Autowired
    PipelineRunner runner;

    @Autowired
    PresenceStore presence;

    @Autowired
    DeviceIdentityCache identityCache;

    TestDevice gw;
    TestDevice c1;
    TestDevice c2;
    TestDevice c3;
    TestDevice c4;
    long now;

    @BeforeEach
    void setUp() {
        long tenant = defaultTenantId();
        gw = createDevice(tenant, "ENABLED");
        jdbc.update("update product set node_type = 'GATEWAY' where product_key = ?", gw.productKey());
        c1 = child(tenant);
        c2 = child(tenant);
        c3 = child(tenant);
        c4 = child(tenant);
        now = System.currentTimeMillis();
        drain();
    }

    private TestDevice child(long tenant) {
        TestDevice c = createDevice(tenant, "ENABLED");
        jdbc.update("update device set gateway_device_id = (select id from device where device_key = ?) "
                + "where device_key = ?", gw.deviceKey(), c.deviceKey());
        identityCache.evict(c.deviceKey());
        return c;
    }

    private void drain() {
        while (runner.claimOnce() > 0) {
            // drain
        }
        while (runner.pollOnce() > 0) {
            // drain
        }
    }

    /** 网关 login：transport 拆出的子设备上线，时间为平台接收时间。 */
    private void loginVia(TestDevice child, long at) {
        bus.publish(new RawMessage(null, child.deviceKey(), MessageType.PRESENCE_CONNECTED, new byte[0], at,
                Map.of("gateway", gw.deviceKey(), "topic", "conduit/" + gw.productKey() + "/" + gw.deviceKey()
                        + "/up/sub/login")));
    }

    /** EMQX 的直连上下线事件（时间取事件自带的 EMQX 时钟）。 */
    private String emqxEvent(TestDevice device, boolean connected, long at) {
        String json = connected
                ? "{\"clientid\":\"%s\",\"connected_at\":%d}".formatted(device.deviceKey(), at)
                : "{\"clientid\":\"%s\",\"disconnected_at\":%d}".formatted(device.deviceKey(), at);
        return bus.publish(new RawMessage(null, device.deviceKey(),
                connected ? MessageType.PRESENCE_CONNECTED : MessageType.PRESENCE_DISCONNECTED,
                json.getBytes(StandardCharsets.UTF_8), at, Map.of()));
    }

    private boolean online(TestDevice d) {
        return presence.get(d.deviceKey()).map(Presence::online).orElse(false);
    }

    /** 上行流里发给某子设备的下线消息（按 source 属性筛选）。 */
    private List<Map<Object, Object>> disconnectsFor(TestDevice d, String source) {
        return redis.opsForStream().range(STREAM, Range.unbounded()).stream()
                .map(r -> r.getValue())
                .filter(v -> d.deviceKey().equals(v.get("dk")))
                .filter(v -> "PRESENCE_DISCONNECTED".equals(v.get("type")))
                .filter(v -> source.equals(v.get("attr.source")))
                .toList();
    }

    private long deadCount() {
        Long size = redis.opsForStream().size("test:dead");
        return size == null ? 0 : size;
    }

    private void apiUnbind(TestDevice child) throws Exception {
        mvc.perform(post("/api/v1/devices/{g}/sub-devices/unbind", gw.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, bearer(loginAsAdmin()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceKeys\":[\"" + child.deviceKey() + "\"]}"))
                .andExpect(status().isOk());
    }

    @Test
    void gatewayDisconnectOfflinesItsChildren() {
        emqxEvent(gw, true, now);
        loginVia(c1, now);
        loginVia(c2, now);
        loginVia(c3, now);
        emqxEvent(c4, true, now);
        drain();
        assertThat(List.of(c1, c2, c3, c4)).allMatch(this::online);
        // 经绑定校验的子设备 login 把网关登记进网关 Key 集合；直连设备不在其中
        assertThat(redis.opsForSet().isMember(GatewayKeyRegistry.KEY, gw.deviceKey())).isTrue();
        assertThat(redis.opsForSet().isMember(GatewayKeyRegistry.KEY, c4.deviceKey())).isFalse();
        long dead = deadCount();

        emqxEvent(gw, false, now + 1000);
        drain();

        assertThat(online(gw)).isFalse();
        assertThat(List.of(c1, c2, c3)).noneMatch(this::online);
        // 直连在线的子设备不受网关掉线影响
        assertThat(online(c4)).isTrue();
        assertThat(presence.get(c4.deviceKey()).map(Presence::via)).contains(PresenceStore.VIA_DIRECT);
        // 每台子设备一条级联下线，写入子设备所在的流：子设备 Key、子设备产品、网关断开时间、gateway / source 属性
        for (TestDevice c : List.of(c1, c2, c3, c4)) {
            assertThat(disconnectsFor(c, "cascade")).singleElement().satisfies(v -> {
                assertThat(v.get("pk")).isEqualTo(c.productKey());
                assertThat(v.get("receivedAt")).isEqualTo(Long.toString(now + 1000));
                assertThat(v.get("attr.gateway")).isEqualTo(gw.deviceKey());
            });
        }
        assertThat(deadCount()).isEqualTo(dead);
        assertThat(runner.claimOnce()).isZero();
    }

    @Test
    void lateCascadeAfterReloginIsRejected() {
        emqxEvent(gw, true, now);
        loginVia(c1, now);
        drain();

        // 网关断开后快速重连并重新 login：login（接收时间更晚）先于级联下线被处理
        emqxEvent(gw, false, now + 1000);
        emqxEvent(gw, true, now + 1500);
        loginVia(c1, now + 2000);
        drain();

        assertThat(disconnectsFor(c1, "cascade")).hasSize(1);
        Presence p = presence.get(c1.deviceKey()).orElseThrow();
        assertThat(p.online()).isTrue();
        assertThat(p.since()).isEqualTo(now + 2000);
        assertThat(online(gw)).isTrue();
    }

    @Test
    void cascadeIsIdempotentOnRedelivery() {
        emqxEvent(gw, true, now);
        loginVia(c1, now);
        loginVia(c2, now);
        drain();
        long dead = deadCount();

        // 同一断开事件处理两次（模拟级联写出后、确认前崩溃导致的重投）：再次级联，重复的下线是空操作
        emqxEvent(gw, false, now + 1000);
        drain();
        emqxEvent(gw, false, now + 1000);
        drain();

        assertThat(disconnectsFor(c1, "cascade")).hasSize(2);
        assertThat(online(c1)).isFalse();
        assertThat(online(c2)).isFalse();

        // 子设备之后经网关重新上线（网关已重连）；再迟到一份旧的断开事件：网关自身不再生效，仍照样级联，
        // 但重新 login 的子设备 since 更晚，拒绝这次迟到的级联
        emqxEvent(gw, true, now + 2000);
        loginVia(c1, now + 3000);
        drain();
        emqxEvent(gw, false, now + 1000);
        drain();

        assertThat(disconnectsFor(c1, "cascade")).hasSize(3);
        assertThat(online(c1)).isTrue();
        assertThat(online(gw)).isTrue();
        assertThat(deadCount()).isEqualTo(dead);
    }

    @Test
    void redeliveredNonAppliedDisconnectStillCascades() {
        emqxEvent(gw, true, now);
        loginVia(c1, now);
        loginVia(c2, now);
        drain();
        long dead = deadCount();

        // 网关断开（now+1000）的级联写出失败、等重投期间，网关已重连（now+1500）并只对仍在线的 c1 重新 login（now+2000）
        emqxEvent(gw, true, now + 1500);
        loginVia(c1, now + 2000);
        drain();
        // 重投的断开：网关自身已不生效（上线更晚），但仍须级联，否则已离线的 c2 会一直停在「经网关在线」
        emqxEvent(gw, false, now + 1000);
        drain();

        assertThat(online(gw)).isTrue();
        assertThat(online(c1)).isTrue();
        assertThat(online(c2)).isFalse();
        assertThat(disconnectsFor(c2, "cascade")).hasSize(1);
        assertThat(deadCount()).isEqualTo(dead);
    }

    @Test
    void unbindOfflinesAndRejectsOldGateway() throws Exception {
        loginVia(c1, now);
        drain();
        assertThat(online(c1)).isTrue();

        apiUnbind(c1);
        drain();

        assertThat(online(c1)).isFalse();
        assertThat(disconnectsFor(c1, "unbind")).singleElement()
                .satisfies(v -> assertThat(v.get("attr.gateway")).isEqualTo(gw.deviceKey()));
        // 旧网关已失去代理权：再 login 进死信，子设备保持离线
        loginVia(c1, System.currentTimeMillis() + 1000);
        drain();
        assertThat(online(c1)).isFalse();
        Optional<String> reason = redis.opsForStream().range("test:dead", Range.unbounded()).stream()
                .map(r -> r.getValue())
                .filter(v -> c1.deviceKey().equals(v.get("dk")))
                .map(v -> (String) v.get("reason"))
                .reduce((a, b) -> b);
        assertThat(reason).contains("SUB_DEVICE_NOT_BOUND");
    }

    @Test
    void gatewayDeleteOfflinesChildren() throws Exception {
        loginVia(c1, now);
        loginVia(c2, now);
        emqxEvent(c3, true, now);
        drain();
        long dead = deadCount();

        mvc.perform(delete("/api/v1/devices/{d}", gw.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, bearer(loginAsAdmin())))
                .andExpect(status().is2xxSuccessful());
        drain();

        assertThat(online(c1)).isFalse();
        assertThat(online(c2)).isFalse();
        // 直连在线的不受影响；网关已删除，下线消息照样被接受（不进死信）
        assertThat(online(c3)).isTrue();
        assertThat(disconnectsFor(c1, "unbind")).hasSize(1);
        assertThat(disconnectsFor(c3, "unbind")).hasSize(1);
        assertThat(deadCount()).isEqualTo(dead);
        // 删除的网关移出网关 Key 集合
        assertThat(redis.opsForSet().isMember(GatewayKeyRegistry.KEY, gw.deviceKey())).isFalse();
    }

    @Test
    void gatewayDisableOfflinesViaGatewayChildrenAndKeepsBinding() throws Exception {
        // 终审 I2：停用网关后，经它在线的子设备离线（来源为该网关的 unbind 下线），直连在线的不受影响，绑定保留
        loginVia(c1, now);
        loginVia(c2, now);
        emqxEvent(c3, true, now);
        drain();
        assertThat(List.of(c1, c2, c3)).allMatch(this::online);
        long dead = deadCount();

        mvc.perform(put("/api/v1/devices/{d}", gw.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, bearer(loginAsAdmin()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"停用的网关\",\"status\":\"DISABLED\"}"))
                .andExpect(status().isOk());
        drain();

        assertThat(online(c1)).isFalse();
        assertThat(online(c2)).isFalse();
        assertThat(online(c3)).isTrue();
        assertThat(disconnectsFor(c1, "unbind")).singleElement()
                .satisfies(v -> assertThat(v.get("attr.gateway")).isEqualTo(gw.deviceKey()));
        assertThat(deadCount()).isEqualTo(dead);
        Long bound = jdbc.queryForObject("select count(*) from device where gateway_device_id = "
                + "(select id from device where device_key = ?)", Long.class, gw.deviceKey());
        assertThat(bound).isEqualTo(4L);

        // 停用网关不能再代理：再 login 进死信，子设备保持离线
        loginVia(c1, System.currentTimeMillis() + 1000);
        drain();
        assertThat(online(c1)).isFalse();
    }

    @Test
    void gatewayRetireOfflinesViaGatewayChildren() throws Exception {
        loginVia(c1, now);
        drain();
        assertThat(online(c1)).isTrue();

        mvc.perform(post("/api/v1/devices/{d}/retire", gw.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, bearer(loginAsAdmin())))
                .andExpect(status().isOk());
        drain();

        assertThat(online(c1)).isFalse();
        assertThat(disconnectsFor(c1, "unbind")).hasSize(1);
    }
}
