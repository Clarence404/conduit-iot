package dev.conduit.server.device.imports;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的批量导入：项目管理员只能导入到自己项目的站点；他项目站点与不存在的站点报同一句
 * 「站点不存在或无权限」，不透露站点是否存在；没有 device.manage 的成员 403；退役接口范围外 404。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class DeviceImportEnforceIT extends IntegrationTestBase {

    String admin;
    String productKey;
    String projectA;
    String siteA;
    String siteB;
    String adminOfA;

    @BeforeEach
    void setUp() throws Exception {
        admin = bearer(loginAsAdmin());
        long tenant = defaultTenantId();
        productKey = JsonPath.read(mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"范围导入产品\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.productKey");
        projectA = unique("pa");
        String projectB = unique("pb");
        long a = jdbc.queryForObject("insert into project(tenant_id, code, name) values (?, ?, '甲项目') returning id",
                Long.class, tenant, projectA);
        long b = jdbc.queryForObject("insert into project(tenant_id, code, name) values (?, ?, '乙项目') returning id",
                Long.class, tenant, projectB);
        siteA = unique("sa");
        siteB = unique("sb");
        jdbc.update("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '甲站点')", tenant, a, siteA);
        jdbc.update("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '乙站点')", tenant, b, siteB);
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        adminOfA = bind(Roles.TENANT_VIEWER, "PROJECT_ADMIN", projectA);
    }

    private String bind(String legacyRole, String roleKey, String projectCode) throws Exception {
        String username = createUser(defaultTenantId(), legacyRole, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        [{"roleKey":"%s","scopeType":"PROJECT","projectCode":"%s"}]
                        """.formatted(roleKey, projectCode))).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private ResultActions upload(String token, String csv, String dryRun) throws Exception {
        return mvc.perform(multipart("/api/v1/device-imports")
                .file(new MockMultipartFile("file", "d.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8)))
                .param("productKey", productKey).param("dryRun", dryRun)
                .header(HttpHeaders.AUTHORIZATION, token));
    }

    @Test
    void foreignProjectSiteIsReportedLikeAMissingSite() throws Exception {
        String csv = "name,siteCode\n甲站点设备," + siteA + "\n乙站点设备," + siteB + "\n不存在的站点设备,no-such-site\n";

        String body = upload(adminOfA, csv, "true").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat((Integer) JsonPath.read(body, "$.valid")).isEqualTo(1);
        List<Integer> rows = JsonPath.read(body, "$.errors[*].row");
        List<String> messages = JsonPath.read(body, "$.errors[*].message");
        assertThat(rows).containsExactly(3, 4);
        assertThat(messages).containsExactly("站点不存在或无权限", "站点不存在或无权限");
    }

    @Test
    void commitOnForeignSiteCreatesNothingAndOwnSiteWorks() throws Exception {
        upload(adminOfA, "name,siteCode\n乙站点设备," + siteB + "\n", "false")
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("select count(*) from device d join product p on p.id = d.product_id "
                + "where p.product_key = ?", Integer.class, productKey)).isZero();

        upload(adminOfA, "name,siteCode\n甲站点设备," + siteA + "\n", "false").andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("select count(*) from device d join product p on p.id = d.product_id "
                + "where p.product_key = ?", Integer.class, productKey)).isEqualTo(1);
    }

    @Test
    void tenantAdminCanImportToAnySite() throws Exception {
        upload(admin, "name,siteCode\n甲站点设备," + siteA + "\n乙站点设备," + siteB + "\n", "false")
                .andExpect(status().isCreated());
    }

    @Test
    void memberWithoutDeviceManageGets403() throws Exception {
        String viewer = bind(Roles.TENANT_VIEWER, "VIEWER", projectA);

        upload(viewer, "name,siteCode\nA," + siteA + "\n", "true").andExpect(status().isForbidden());
    }

    @Test
    void retireOutsideScopeIs404() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        jdbc.update("update device set site_id = (select id from site where code = ?) where device_key = ?",
                siteB, d.deviceKey());

        mvc.perform(post("/api/v1/devices/{dk}/retire", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, adminOfA))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select status from device where device_key = ?", String.class, d.deviceKey()))
                .isEqualTo("ENABLED");
    }
}
