package dev.conduit.server.device.gateway;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的子设备绑定：网关与子设备都要在调用者范围内，范围外一律 404；
 * 只读成员能查子设备列表、不能绑定 / 解绑。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class GatewayBindingApiEnforceIT extends IntegrationTestBase {

    @org.springframework.beans.factory.annotation.Autowired
    dev.conduit.server.presence.PresenceStore presenceStore;

    String admin;
    String projectCode;
    String siteA;
    String siteB;
    String gateway;
    String childInA;
    String childInB;

    @BeforeEach
    void setUp() throws Exception {
        admin = bearer(loginAsAdmin());
        long tenant = defaultTenantId();
        projectCode = unique("p");
        long project = jdbc.queryForObject("insert into project(tenant_id, code, name) values (?, ?, '网关项目') returning id",
                Long.class, tenant, projectCode);
        siteA = unique("sa");
        siteB = unique("sb");
        long a = jdbc.queryForObject("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '甲站点') returning id",
                Long.class, tenant, project, siteA);
        long b = jdbc.queryForObject("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '乙站点') returning id",
                Long.class, tenant, project, siteB);
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        String gwProduct = createProduct("GATEWAY");
        String meterProduct = createProduct("DIRECT");
        gateway = createDevice(gwProduct, siteA);
        childInA = createDevice(meterProduct, siteA);
        childInB = createDevice(meterProduct, siteB);
    }

    private String createProduct(String nodeType) throws Exception {
        return JsonPath.read(mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"范围产品\",\"nodeType\":\"" + nodeType + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.productKey");
    }

    private String createDevice(String productKey, String siteCode) throws Exception {
        return JsonPath.read(mvc.perform(post("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productKey\":\"" + productKey + "\",\"name\":\"设备\",\"siteCode\":\"" + siteCode + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.device.deviceKey");
    }

    private String boundTo(String roleKey, String siteCode) throws Exception {
        String username = createUser(defaultTenantId(), Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"" + roleKey + "\",\"scopeType\":\"SITE\",\"projectCode\":\"" + projectCode
                        + "\",\"siteCode\":\"" + siteCode + "\"}]")).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private ResultActions bind(String token, String gw, String child) throws Exception {
        return mvc.perform(post("/api/v1/devices/{g}/sub-devices", gw).header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"deviceKeys\":[\"" + child + "\"]}"));
    }

    @Test
    void outOfScopeChildIs404AndNothingIsBound() throws Exception {
        String operatorA = boundTo("OPERATOR", siteA);

        bind(operatorA, gateway, childInB).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select gateway_device_id from device where device_key = ?", Long.class, childInB))
                .isNull();
        bind(operatorA, gateway, childInA).andExpect(status().isOk());
    }

    @Test
    void outOfScopeGatewayIs404() throws Exception {
        String operatorB = boundTo("OPERATOR", siteB);

        bind(operatorB, gateway, childInB).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/devices/{g}/sub-devices", gateway).header(HttpHeaders.AUTHORIZATION, operatorB))
                .andExpect(status().isNotFound());
    }

    /** 上限按网关的全部子设备计数：只看得到甲站点的运维员不能因为乙站点的子设备不可见而突破 200 台。 */
    @Test
    void limitCountsChildrenOutsideTheCallersScope() throws Exception {
        long gwId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, gateway);
        long tenant = defaultTenantId();
        long productId = jdbc.queryForObject("select product_id from device where device_key = ?", Long.class, childInB);
        long siteBId = jdbc.queryForObject("select id from site where code = ?", Long.class, siteB);
        jdbc.update("""
                insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status,
                                    gateway_device_id)
                select ?, ?, ?, 'enf' || g || ?, 'x', 'h', 's', 'ENABLED', ? from generate_series(1, 200) g
                """, tenant, productId, siteBId, unique("k"), gwId);
        String operatorA = boundTo("OPERATOR", siteA);

        bind(operatorA, gateway, childInA).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_SUB_DEVICES"));
    }

    @Test
    void viewerCanListButCannotBind() throws Exception {
        bind(admin, gateway, childInA).andExpect(status().isOk());
        String viewer = boundTo("VIEWER", siteA);

        mvc.perform(get("/api/v1/devices/{g}/sub-devices", gateway).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        bind(viewer, gateway, childInB).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/devices/{g}/sub-devices/unbind", gateway).header(HttpHeaders.AUTHORIZATION, viewer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"deviceKeys\":[\"" + childInA + "\"]}"))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select gateway_device_id is not null from device where device_key = ?",
                Boolean.class, childInA)).isTrue();
    }

    /** 子设备的网关不在调用者范围内：gatewayKey / gatewayName 为空，hasGateway 仍为 true（界面显示「经网关（无权查看）」）。 */
    @Test
    void outOfScopeGatewayHiddenButHasGatewayKept() throws Exception {
        bind(admin, gateway, childInB).andExpect(status().isOk());
        String viewerB = boundTo("VIEWER", siteB);

        mvc.perform(get("/api/v1/devices/{d}", childInB).header(HttpHeaders.AUTHORIZATION, viewerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.gatewayKey").doesNotExist())
                .andExpect(jsonPath("$.gatewayName").doesNotExist())
                .andExpect(jsonPath("$.hasGateway").value(true));
        mvc.perform(get("/api/v1/devices/{d}", childInB).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.gatewayKey").value(gateway))
                .andExpect(jsonPath("$.hasGateway").value(true));
    }

    /** 子设备经网关在线、网关不在调用者范围内：onlineVia 只有 gateway，不含网关 Key；有权者仍见 gateway:{Key}。 */
    @Test
    void outOfScopeGatewayKeyNotExposedInOnlineVia() throws Exception {
        bind(admin, gateway, childInB).andExpect(status().isOk());
        presenceStore.apply(childInB, true, System.currentTimeMillis(), null,
                dev.conduit.server.presence.PresenceStore.viaGateway(gateway));
        String viewerB = boundTo("VIEWER", siteB);

        String body = mvc.perform(get("/api/v1/devices/{d}", childInB).header(HttpHeaders.AUTHORIZATION, viewerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(true))
                .andExpect(jsonPath("$.onlineVia").value("gateway"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(gateway);
        mvc.perform(get("/api/v1/devices/{d}", childInB).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.onlineVia").value("gateway:" + gateway));
    }
}
