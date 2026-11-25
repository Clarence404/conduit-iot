package dev.conduit.server.command;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
 * enforce 授权模式下的指令下发：按 device.command 与项目 / 站点范围执行。
 * 运维人员绑定在另一站点 → 404（范围外设备）；只读成员（没有 device.command）→ 404（与其他设备写操作一致），但可读指令记录；
 * 运维人员绑定在设备所在站点 → 202；跨租户设备 → 404。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class CommandApiEnforceIT extends IntegrationTestBase {

    private static final String OPEN = "{\"service\":\"setValve\",\"params\":{\"open\":true}}";

    @Autowired
    PresenceStore presence;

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
        long project = jdbc.queryForObject("insert into project(tenant_id, code, name) values (?, ?, '指令项目') returning id",
                Long.class, tenant, projectCode);
        siteA = unique("s");
        siteB = unique("s");
        long a = jdbc.queryForObject("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '一号站点') returning id",
                Long.class, tenant, project, siteA);
        jdbc.update("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '二号站点')", tenant, project, siteB);
        device = onlineDevice(tenant);
        jdbc.update("update device set site_id = ? where device_key = ?", a, device.deviceKey());
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
    }

    private TestDevice onlineDevice(long tenantId) {
        TestDevice d = createDevice(tenantId, "ENABLED");
        jdbc.update("insert into product_service (tenant_id, product_id, identifier, name, input_params, timeout_seconds) "
                + "select tenant_id, id, 'setValve', '设置阀门', cast(? as jsonb), 10 from product where product_key = ?",
                "[{\"identifier\":\"open\",\"name\":\"开关\",\"dataType\":\"BOOL\",\"required\":true}]", d.productKey());
        presence.apply(d.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        return d;
    }

    /** 建只读用户并绑定为指定站点的运维人员，返回其令牌。 */
    private String operatorAt(String siteCode) throws Exception {
        String username = createUser(defaultTenantId(), Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        [{"roleKey":"OPERATOR","scopeType":"SITE","projectCode":"%s","siteCode":"%s"}]
                        """.formatted(projectCode, siteCode))).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private ResultActions issue(String token, String deviceKey) throws Exception {
        return mvc.perform(post("/api/v1/devices/{dk}/commands", deviceKey).header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(OPEN));
    }

    private int commandCount(String deviceKey) {
        return jdbc.queryForObject("select count(*) from device_command where device_key = ?", Integer.class, deviceKey);
    }

    @Test
    void operatorBoundToAnotherSiteGets404() throws Exception {
        issue(operatorAt(siteB), device.deviceKey()).andExpect(status().isNotFound());
        assertThat(commandCount(device.deviceKey())).isZero();
    }

    @Test
    void viewerWithoutCommandPermissionGets404ButCanReadRecords() throws Exception {
        String viewer = bearer(login(createUser(defaultTenantId(), Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        issue(viewer, device.deviceKey()).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/devices/{dk}/commands", device.deviceKey()).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        assertThat(commandCount(device.deviceKey())).isZero();
    }

    @Test
    void operatorAtDeviceSiteCanIssue() throws Exception {
        issue(operatorAt(siteA), device.deviceKey()).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"));
        assertThat(commandCount(device.deviceKey())).isEqualTo(1);
    }

    @Test
    void tenantAdminCanIssueButForeignTenantDeviceIs404() throws Exception {
        issue(admin, device.deviceKey()).andExpect(status().isAccepted());
        TestDevice foreign = onlineDevice(createTenant("cmd-"));
        issue(admin, foreign.deviceKey()).andExpect(status().isNotFound());
        assertThat(commandCount(foreign.deviceKey())).isZero();
    }
}
