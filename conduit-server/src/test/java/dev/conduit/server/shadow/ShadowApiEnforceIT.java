package dev.conduit.server.shadow;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.LatestValueStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的设备影子：读按 device.read、改按 device.command 与项目 / 站点范围执行。
 * 范围外 404；只读成员不能修改（404）但能读；站点运维人员可改；只有 device.read 没有 telemetry.latest.read 的身份
 * 读影子时看不到上报值与同步状态。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class ShadowApiEnforceIT extends IntegrationTestBase {

    private static final String SET_VALVE = "{\"desired\":{\"valve\":1}}";

    @Autowired
    PresenceStore presence;

    @Autowired
    LatestValueStore latest;

    private String admin;
    private String projectCode;
    private String siteA;
    private String siteB;
    private TestDevice device;

    @BeforeEach
    void setUp() throws Exception {
        admin = bearer(loginAsAdmin());
        long tenant = defaultTenantId();
        projectCode = unique("p");
        long project = jdbc.queryForObject("insert into project(tenant_id, code, name) values (?, ?, '影子项目') returning id",
                Long.class, tenant, projectCode);
        siteA = unique("s");
        siteB = unique("s");
        long a = jdbc.queryForObject("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '一号站点') returning id",
                Long.class, tenant, project, siteA);
        jdbc.update("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '二号站点')", tenant, project, siteB);
        device = createDevice(tenant, "ENABLED");
        insertProperty(device.productKey(), "valve", "阀门", "ENUM", null, null, null, null,
                "[{\"value\":0,\"label\":\"关闭\"},{\"value\":1,\"label\":\"开启\"}]");
        jdbc.update("update product_property set writable = true where identifier = 'valve' "
                + "and product_id = (select id from product where product_key = ?)", device.productKey());
        jdbc.update("update device set site_id = ? where device_key = ?", a, device.deviceKey());
        presence.apply(device.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
    }

    /** 建只读用户并按给定角色绑定到范围，返回其令牌。 */
    private String bound(String roleKey, String scopeJson) throws Exception {
        String username = createUser(defaultTenantId(), Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"" + roleKey + "\"," + scopeJson + "}]")).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private String operatorAt(String siteCode) throws Exception {
        return bound("OPERATOR", "\"scopeType\":\"SITE\",\"projectCode\":\"" + projectCode + "\",\"siteCode\":\"" + siteCode + "\"");
    }

    private ResultActions patchDesired(String token) throws Exception {
        return mvc.perform(patch("/api/v1/devices/{dk}/shadow/desired", device.deviceKey())
                .header(HttpHeaders.AUTHORIZATION, token).contentType(MediaType.APPLICATION_JSON).content(SET_VALVE));
    }

    private ResultActions getShadow(String token) throws Exception {
        return mvc.perform(get("/api/v1/devices/{dk}/shadow", device.deviceKey()).header(HttpHeaders.AUTHORIZATION, token));
    }

    @Test
    void outOfScopeOperatorGets404() throws Exception {
        String other = operatorAt(siteB);
        getShadow(other).andExpect(status().isNotFound());
        patchDesired(other).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/devices/{dk}/shadow/resync", device.deviceKey()).header(HttpHeaders.AUTHORIZATION, other))
                .andExpect(status().isNotFound());
    }

    @Test
    void viewerCannotPatchButCanReadAndOperatorAtSiteCanPatch() throws Exception {
        String viewer = bearer(login(createUser(defaultTenantId(), Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        patchDesired(viewer).andExpect(status().isNotFound());
        getShadow(viewer).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(0));
        patchDesired(operatorAt(siteA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.dispatch").value("SENT"));
        patchDesired(admin).andExpect(status().isOk()).andExpect(jsonPath("$.dispatch").value("UNCHANGED"));
    }

    @Test
    void shadowHidesReportedWithoutLatestPermission() throws Exception {
        patchDesired(admin).andExpect(status().isOk());
        jdbc.update("update device_shadow set acked_version = 1 where device_id = "
                + "(select id from device where device_key = ?)", device.deviceKey());
        latest.update(device.deviceKey(), 1_000L, Map.of("valve", 1));

        getShadow(admin).andExpect(status().isOk())
                .andExpect(jsonPath("$.reportedVisible").value(true))
                .andExpect(jsonPath("$.status").value("SYNCED"))
                .andExpect(jsonPath("$.properties[0].reported").value(1))
                .andExpect(jsonPath("$.properties[0].state").value("SYNCED"));

        String key = "CUSTOM_" + unique("SHADOWREAD").toUpperCase();
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"roleKey":"%s","name":"只读设备","scopeMask":"PROJECT","status":"ACTIVE",
                         "permissions":["device.read"]}
                        """.formatted(key))).andExpect(status().isOk());
        String deviceOnly = bound(key, "\"scopeType\":\"PROJECT\",\"projectCode\":\"" + projectCode + "\"");

        // 只有 device.read：最新值接口不可用，影子接口只给期望值
        mvc.perform(get("/api/v1/devices/{dk}/latest", device.deviceKey()).header(HttpHeaders.AUTHORIZATION, deviceOnly))
                .andExpect(status().isNotFound());
        getShadow(deviceOnly).andExpect(status().isOk())
                .andExpect(jsonPath("$.reportedVisible").value(false))
                .andExpect(jsonPath("$.status").doesNotExist())
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(jsonPath("$.properties[0].desired").value(1))
                .andExpect(jsonPath("$.properties[0].reported").doesNotExist())
                .andExpect(jsonPath("$.properties[0].reportedTs").doesNotExist())
                .andExpect(jsonPath("$.properties[0].state").doesNotExist());
        patchDesired(deviceOnly).andExpect(status().isNotFound());
    }
}
