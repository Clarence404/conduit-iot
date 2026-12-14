package dev.conduit.server.device.gateway;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 网关与子设备绑定（V0.4-D，shadow 授权模式）：绑定 / 解绑 / 列表、类型与上限约束、跨租户 404、
 * 产品节点类型锁定、设备视图与列表筛选、身份缓存回源带网关 id 并在绑定变化后被清、解绑事件与删除网关释放子设备。
 */
@RecordApplicationEvents
class GatewayBindingApiIT extends IntegrationTestBase {

    @Autowired
    DeviceIdentityCache cache;

    @Autowired
    DeviceIdentityLookup lookup;

    @Autowired
    ApplicationEvents events;

    @Autowired
    dev.conduit.server.presence.PresenceStore presenceStore;

    String auth;
    String gatewayProduct;
    String directProduct;
    String gateway;

    @BeforeEach
    void setUp() throws Exception {
        auth = bearer(loginAsAdmin());
        gatewayProduct = createProduct("网关产品", "GATEWAY");
        directProduct = createProduct("电表产品", null);
        gateway = createDevice(gatewayProduct, "1号网关");
    }

    private String createProduct(String name, String nodeType) throws Exception {
        String json = nodeType == null ? "{\"name\":\"" + name + "\"}"
                : "{\"name\":\"" + name + "\",\"nodeType\":\"" + nodeType + "\"}";
        String body = mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.productKey");
    }

    private String createDevice(String productKey, String name) throws Exception {
        String body = mvc.perform(post("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productKey\":\"" + productKey + "\",\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.device.deviceKey");
    }

    private ResultActions bind(String gw, String... children) throws Exception {
        return mvc.perform(post("/api/v1/devices/{g}/sub-devices", gw).header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON).content(keys(children)));
    }

    private ResultActions unbind(String gw, String... children) throws Exception {
        return mvc.perform(post("/api/v1/devices/{g}/sub-devices/unbind", gw).header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON).content(keys(children)));
    }

    private static String keys(String... children) {
        return "{\"deviceKeys\":[" + String.join(",", java.util.Arrays.stream(children)
                .map(k -> "\"" + k + "\"").toList()) + "]}";
    }

    private ResultActions children(String gw) throws Exception {
        return mvc.perform(get("/api/v1/devices/{g}/sub-devices", gw).header(HttpHeaders.AUTHORIZATION, auth));
    }

    @Test
    void bindAndListChildren() throws Exception {
        String m1 = createDevice(directProduct, "电表1");
        String m2 = createDevice(directProduct, "电表2");

        bind(gateway, m1, m2).andExpect(status().isOk()).andExpect(jsonPath("$.bound").value(2));

        children(gateway).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].deviceKey").value(m2))
                .andExpect(jsonPath("$.items[1].deviceKey").value(m1));
        mvc.perform(get("/api/v1/devices/{d}", m1).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.gatewayKey").value(gateway))
                .andExpect(jsonPath("$.gatewayName").value("1号网关"))
                .andExpect(jsonPath("$.hasGateway").value(true));
        mvc.perform(get("/api/v1/devices/{d}", gateway).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.gatewayKey").doesNotExist())
                .andExpect(jsonPath("$.hasGateway").value(false));

        unbind(gateway, m1).andExpect(status().isOk()).andExpect(jsonPath("$.unbound").value(1));
        children(gateway).andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/api/v1/devices/{d}", m1).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.gatewayKey").doesNotExist())
                .andExpect(jsonPath("$.hasGateway").value(false));
    }

    /** 在线来源 onlineVia：离线为空，直连为 direct，经网关为 gateway:{网关 Key}（详情与列表同口径）。 */
    @Test
    void deviceViewCarriesOnlineVia() throws Exception {
        String m1 = createDevice(directProduct, "电表1");
        String m2 = createDevice(directProduct, "电表2");
        bind(gateway, m1).andExpect(status().isOk());
        mvc.perform(get("/api/v1/devices/{d}", m1).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.online").value(false)).andExpect(jsonPath("$.onlineVia").doesNotExist());

        long now = System.currentTimeMillis();
        presenceStore.apply(m1, true, now, null, dev.conduit.server.presence.PresenceStore.viaGateway(gateway));
        presenceStore.apply(m2, true, now, "10.0.0.1");

        mvc.perform(get("/api/v1/devices/{d}", m1).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.online").value(true)).andExpect(jsonPath("$.onlineVia").value("gateway:" + gateway));
        mvc.perform(get("/api/v1/devices/{d}", m2).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.onlineVia").value("direct"));
        children(gateway).andExpect(jsonPath("$.items[0].onlineVia").value("gateway:" + gateway));
    }

    @Test
    void bindingTwiceToSameGatewayIsIdempotent() throws Exception {
        String m1 = createDevice(directProduct, "电表1");
        bind(gateway, m1).andExpect(status().isOk());
        bind(gateway, m1).andExpect(status().isOk());
        children(gateway).andExpect(jsonPath("$.total").value(1));
    }

    @Test
    void bindToNonGatewayIs400() throws Exception {
        String direct = createDevice(directProduct, "直连设备");
        String m1 = createDevice(directProduct, "电表1");

        bind(direct, m1).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("NOT_A_GATEWAY"));
        children(direct).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("NOT_A_GATEWAY"));
    }

    @Test
    void gatewayToGatewayRejected() throws Exception {
        String other = createDevice(gatewayProduct, "2号网关");

        bind(gateway, other).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("GATEWAY_CANNOT_BE_CHILD"));
        assertThat(jdbc.queryForObject("select count(*) from device where gateway_device_id = (select id from device where device_key = ?)",
                Integer.class, gateway)).isZero();
    }

    @Test
    void childBoundElsewhereConflict() throws Exception {
        String other = createDevice(gatewayProduct, "2号网关");
        String m1 = createDevice(directProduct, "电表1");
        bind(other, m1).andExpect(status().isOk());

        bind(gateway, m1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ALREADY_BOUND"));
        // 先解绑才能绑到另一台网关
        unbind(other, m1).andExpect(status().isOk());
        bind(gateway, m1).andExpect(status().isOk());
    }

    @Test
    void batchWithOneBadChildBindsNothing() throws Exception {
        String m1 = createDevice(directProduct, "电表1");
        String other = createDevice(gatewayProduct, "2号网关");

        bind(gateway, m1, other).andExpect(status().isBadRequest());

        children(gateway).andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void limit200Enforced() throws Exception {
        long gwId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, gateway);
        long tenant = defaultTenantId();
        long productId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, directProduct);
        long siteId = jdbc.queryForObject("select id from site where tenant_id = ? and is_default", Long.class, tenant);
        jdbc.update("""
                insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status,
                                    gateway_device_id)
                select ?, ?, ?, 'lim' || g || ?, 'x', 'h', 's', 'ENABLED', ? from generate_series(1, 200) g
                """, tenant, productId, siteId, unique("k"), gwId);
        String extra = createDevice(directProduct, "第201台");

        bind(gateway, extra).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_SUB_DEVICES"));
    }

    @Test
    void nodeTypeImmutableWithDevices() throws Exception {
        // 已有设备的网关产品不能改回直连；已有设备的直连产品不能改成网关
        mvc.perform(put("/api/v1/products/{p}", gatewayProduct).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"网关产品\",\"nodeType\":\"DIRECT\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NODE_TYPE_LOCKED"));
        createDevice(directProduct, "电表1");
        mvc.perform(put("/api/v1/products/{p}", directProduct).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"电表产品\",\"nodeType\":\"GATEWAY\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NODE_TYPE_LOCKED"));
        // 不带 nodeType 或值不变都可以
        mvc.perform(put("/api/v1/products/{p}", gatewayProduct).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"网关产品改名\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nodeType").value("GATEWAY"));
        // 没有设备的产品可以修改
        String empty = createProduct("空产品", null);
        mvc.perform(put("/api/v1/products/{p}", empty).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"空产品\",\"nodeType\":\"GATEWAY\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nodeType").value("GATEWAY"));
    }

    @Test
    void productViewCarriesNodeType() throws Exception {
        mvc.perform(get("/api/v1/products/{p}", gatewayProduct).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.nodeType").value("GATEWAY"));
        mvc.perform(get("/api/v1/products/{p}", directProduct).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.nodeType").value("DIRECT"));
        mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"坏类型\",\"nodeType\":\"HUB\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void crossTenantChildNotFound() throws Exception {
        long other = createTenant("gwx");
        TestDevice foreign = createDevice(other, "ENABLED");

        bind(gateway, foreign.deviceKey()).andExpect(status().isNotFound());
        bind(gateway, "no-such-device").andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select gateway_device_id from device where device_key = ?", Long.class,
                foreign.deviceKey())).isNull();
    }

    @Test
    void accessFilterSeparatesDirectAndGatewayDevices() throws Exception {
        String m1 = createDevice(directProduct, "电表1");
        String m2 = createDevice(directProduct, "电表2");
        bind(gateway, m1).andExpect(status().isOk());

        String viaGateway = mvc.perform(get("/api/v1/devices").param("productKey", directProduct).param("access", "GATEWAY")
                        .header(HttpHeaders.AUTHORIZATION, auth)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String direct = mvc.perform(get("/api/v1/devices").param("productKey", directProduct).param("access", "DIRECT")
                        .header(HttpHeaders.AUTHORIZATION, auth)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat((List<String>) JsonPath.read(viaGateway, "$.items[*].deviceKey")).containsExactly(m1);
        assertThat((List<String>) JsonPath.read(direct, "$.items[*].deviceKey")).containsExactly(m2);
        assertThat((List<String>) JsonPath.read(viaGateway, "$.items[*].gatewayKey")).containsExactly(gateway);
        mvc.perform(get("/api/v1/devices").param("access", "BOGUS").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isBadRequest());
    }

    @Test
    void identityLoadedFromDatabaseCarriesGatewayIdAndCacheIsClearedOnBindAndUnbind() throws Exception {
        String m1 = createDevice(directProduct, "电表1");
        long gwId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, gateway);
        assertThat(lookup.find(m1).orElseThrow().gatewayDeviceId()).isNull();
        assertThat(cache.get(m1)).isPresent();

        bind(gateway, m1).andExpect(status().isOk());
        assertThat(cache.get(m1)).as("绑定后缓存被清").isEmpty();
        DeviceIdentity bound = lookup.find(m1).orElseThrow();
        assertThat(bound.gatewayDeviceId()).isEqualTo(gwId);
        assertThat(cache.get(m1)).contains(bound);

        unbind(gateway, m1).andExpect(status().isOk());
        assertThat(cache.get(m1)).as("解绑后缓存被清").isEmpty();
        assertThat(lookup.find(m1).orElseThrow().gatewayDeviceId()).isNull();
    }

    @Test
    void unbindPublishesOneEventPerRequest() throws Exception {
        String m1 = createDevice(directProduct, "电表1");
        String m2 = createDevice(directProduct, "电表2");
        bind(gateway, m1, m2).andExpect(status().isOk());
        assertThat(events.stream(SubDeviceUnboundEvent.class).count()).isZero();

        unbind(gateway, m1, m2).andExpect(status().isOk());

        assertThat(events.stream(SubDeviceUnboundEvent.class)).singleElement().satisfies(e -> {
            assertThat(e.childKeys()).containsExactlyInAnyOrder(m1, m2);
            assertThat(e.oldGatewayKey()).isEqualTo(gateway);
            assertThat(e.gatewayDeleted()).isFalse();
        });
        // 解绑未绑在该网关的设备是空操作，不发事件
        long before = events.stream(SubDeviceUnboundEvent.class).count();
        unbind(gateway, m1).andExpect(status().isOk()).andExpect(jsonPath("$.unbound").value(0));
        assertThat(events.stream(SubDeviceUnboundEvent.class).count()).isEqualTo(before);
    }

    @Test
    void deletingGatewayFreesChildrenAndPublishesEvents() throws Exception {
        String m1 = createDevice(directProduct, "电表1");
        bind(gateway, m1).andExpect(status().isOk());
        lookup.find(m1);

        mvc.perform(delete("/api/v1/devices/{d}", gateway).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/v1/devices/{d}", m1).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.gatewayKey").doesNotExist());
        assertThat(cache.get(m1)).isEmpty();
        assertThat(events.stream(SubDeviceUnboundEvent.class)
                .filter(e -> e.childKeys().equals(java.util.List.of(m1)) && e.oldGatewayKey().equals(gateway)
                        && e.gatewayDeleted()).count()).isEqualTo(1);
    }
}
