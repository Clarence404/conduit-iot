package dev.conduit.server.ota;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的单台升级：发起与取消按 device.command、查询按 device.read，并受项目 / 站点范围限制。
 * 范围外 404；站点运维员（OPERATOR，有 device.command）可发起与取消；只读成员能查记录，发起与取消与其他设备子资源写操作
 * 一样统一 404（PermissionGateFilter：直接资源访问无权时 404，不区分「不存在」与「无权」）。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class OtaUpgradeEnforceIT extends IntegrationTestBase {

    @Autowired
    PresenceStore presence;

    private String admin;
    private String projectCode;
    private String siteA;
    private String siteB;
    private TestDevice device;
    private long packageId;

    @BeforeEach
    void setUp() throws Exception {
        admin = bearer(loginAsAdmin());
        long tenant = defaultTenantId();
        projectCode = unique("p");
        long project = jdbc.queryForObject("insert into project(tenant_id, code, name) values (?, ?, '升级项目') returning id",
                Long.class, tenant, projectCode);
        siteA = unique("s");
        siteB = unique("s");
        long a = jdbc.queryForObject("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '一号站点') returning id",
                Long.class, tenant, project, siteA);
        jdbc.update("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '二号站点')", tenant, project, siteB);
        device = createDevice(tenant, "ENABLED");
        jdbc.update("update device set site_id = ? where device_key = ?", a, device.deviceKey());
        presence.apply(device.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        String body = mvc.perform(multipart("/api/v1/products/{pk}/firmware", device.productKey())
                        .file(new MockMultipartFile("file", "fw.bin", "application/octet-stream", new byte[]{1, 2}))
                        .param("version", "3.0.0").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        packageId = ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    /** 建用户并按给定角色绑定到站点，返回其令牌。 */
    private String bound(String roleKey, String siteCode) throws Exception {
        String username = createUser(defaultTenantId(), Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"" + roleKey + "\",\"scopeType\":\"SITE\",\"projectCode\":\"" + projectCode
                        + "\",\"siteCode\":\"" + siteCode + "\"}]")).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private ResultActions issue(String token) throws Exception {
        return mvc.perform(post("/api/v1/devices/{dk}/ota-upgrades", device.deviceKey())
                .header(HttpHeaders.AUTHORIZATION, token).contentType(MediaType.APPLICATION_JSON)
                .content("{\"packageId\":" + packageId + "}"));
    }

    private ResultActions list(String token) throws Exception {
        return mvc.perform(get("/api/v1/devices/{dk}/ota-upgrades", device.deviceKey())
                .header(HttpHeaders.AUTHORIZATION, token));
    }

    private ResultActions cancel(String token, String id) throws Exception {
        return mvc.perform(post("/api/v1/devices/{dk}/ota-upgrades/{id}/cancel", device.deviceKey(), id)
                .header(HttpHeaders.AUTHORIZATION, token));
    }

    @Test
    void outOfScopeIs404() throws Exception {
        String id = JsonPath.read(issue(admin).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString(), "$.id");
        String other = bound("OPERATOR", siteB);

        issue(other).andExpect(status().isNotFound());
        list(other).andExpect(status().isNotFound());
        cancel(other, id).andExpect(status().isNotFound());
    }

    @Test
    void operatorAtSiteCanIssueAndCancel() throws Exception {
        String operator = bound("OPERATOR", siteA);

        String id = JsonPath.read(issue(operator).andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("NOTIFIED"))
                .andReturn().getResponse().getContentAsString(), "$.id");
        list(operator).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(id));
        cancel(operator, id).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("CANCELLED"));
    }

    @Test
    void viewerCanListButCannotIssueOrCancel() throws Exception {
        String id = JsonPath.read(issue(admin).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString(), "$.id");
        String viewer = bound("VIEWER", siteA);

        list(viewer).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        issue(viewer).andExpect(status().isNotFound());
        cancel(viewer, id).andExpect(status().isNotFound());
    }
}
