package dev.conduit.server.credential;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的在线轮换：发起与取消按 device.secret.rotate、查询按 device.read，并受项目 / 站点范围限制。
 * 范围外 404；站点运维员（OPERATOR，有 device.secret.rotate）可发起与取消；只读成员能查记录、不能发起
 * （设备子资源的写操作无权时与其他设备写操作一样统一 404，见 PermissionGateFilter）。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class CredentialRotationEnforceIT extends IntegrationTestBase {

    @Autowired
    PresenceStore presence;

    @Autowired
    CredentialRotationSweeper sweeper;

    private String admin;
    private String projectCode;
    private String siteA;
    private String siteB;
    private TestDevice device;

    @BeforeEach
    void setUp() throws Exception {
        sweeper.stop();
        admin = bearer(loginAsAdmin());
        long tenant = defaultTenantId();
        projectCode = unique("p");
        long project = jdbc.queryForObject("insert into project(tenant_id, code, name) values (?, ?, '轮换项目') returning id",
                Long.class, tenant, projectCode);
        siteA = unique("s");
        siteB = unique("s");
        long a = jdbc.queryForObject("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '一号站点') returning id",
                Long.class, tenant, project, siteA);
        jdbc.update("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '二号站点')", tenant, project, siteB);
        device = createDevice(tenant, "ENABLED");
        jdbc.update("update device set site_id = ? where device_key = ?", a, device.deviceKey());
        presence.apply(device.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
    }

    @AfterEach
    void restartSweeper() {
        sweeper.start();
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
        return mvc.perform(post("/api/v1/devices/{dk}/credential-rotations", device.deviceKey())
                .header(HttpHeaders.AUTHORIZATION, token));
    }

    private ResultActions list(String token) throws Exception {
        return mvc.perform(get("/api/v1/devices/{dk}/credential-rotations", device.deviceKey())
                .header(HttpHeaders.AUTHORIZATION, token));
    }

    @Test
    void outOfScopeIs404() throws Exception {
        String id = JsonPath.read(issue(admin).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString(), "$.id");
        String other = bound("OPERATOR", siteB);

        issue(other).andExpect(status().isNotFound());
        list(other).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations/{id}/cancel", device.deviceKey(), id)
                .header(HttpHeaders.AUTHORIZATION, other)).andExpect(status().isNotFound());
    }

    @Test
    void operatorAtSiteCanIssueAndCancel() throws Exception {
        String operator = bound("OPERATOR", siteA);

        String id = JsonPath.read(issue(operator).andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("PENDING"))
                .andReturn().getResponse().getContentAsString(), "$.id");
        list(operator).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(id));
        mvc.perform(post("/api/v1/devices/{dk}/credential-rotations/{id}/cancel", device.deviceKey(), id)
                        .header(HttpHeaders.AUTHORIZATION, operator))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CANCELLED"));
    }

    @Test
    void viewerCanListButCannotIssue() throws Exception {
        issue(admin).andExpect(status().isCreated());
        String viewer = bound("VIEWER", siteA);

        list(viewer).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        // enforce 下设备子资源的写操作无权时统一 404（与指令、影子一致）
        issue(viewer).andExpect(status().isNotFound());
    }
}
