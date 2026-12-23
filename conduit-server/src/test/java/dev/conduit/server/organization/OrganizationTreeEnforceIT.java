package dev.conduit.server.organization;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static dev.conduit.server.organization.OrganizationTreeIT.childCodes;
import static dev.conduit.server.organization.OrganizationTreeIT.node;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的组织树（V0.6-A spec 2.4 第一行、3.1）：项目 / 站点 / 资产分别按各自的 read 权限过滤，
 * 只有站点授权时项目为占位节点（不可访问、无计数），计数只含有 device.read 的设备，站点不可见的资产不出现。
 * <p>每个测试用独立租户：项目 PA（站点 A1 含资产 X、站点 A2 含资产 Y）、项目 PB（站点 B1）。
 * 设备 a1（A1 直挂）、x（X）、a2（A2）、b1（B1）。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class OrganizationTreeEnforceIT extends IntegrationTestBase {

    @Autowired
    ObjectMapper json;

    private long tenant;
    private String admin;
    private String productKey;
    private String pa;
    private String pb;
    private String a1;
    private String a2;
    private String b1;
    private String assetX;
    private String assetY;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("ote-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        // 首次访问使旧租户管理员被接管为兼容 OWNER（与其他 enforce 测试相同）
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '组织树授权产品')", tenant, productKey);
        pa = unique("p");
        pb = unique("p");
        long paId = project(pa, "项目甲");
        long pbId = project(pb, "项目乙");
        a1 = unique("s");
        a2 = unique("s");
        b1 = unique("s");
        long a1Id = site(paId, a1, "甲一站");
        long a2Id = site(paId, a2, "甲二站");
        long b1Id = site(pbId, b1, "乙一站");
        assetX = unique("a");
        assetY = unique("a");
        long xId = asset(a1Id, assetX, "甲一站设备区");
        asset(a2Id, assetY, "甲二站设备区");
        device(a1Id, null, "a1");
        device(a1Id, xId, "x");
        device(a2Id, null, "a2");
        device(b1Id, null, "b1");
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from asset where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private long project(String code, String name) {
        return jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, ?) returning id",
                Long.class, tenant, code, name);
    }

    private long site(long project, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, project, code, name);
    }

    private long asset(long site, String code, String name) {
        return jdbc.queryForObject("insert into asset (tenant_id, site_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, site, code, name);
    }

    private void device(long site, Long asset, String label) {
        jdbc.update("insert into device (tenant_id, product_id, site_id, asset_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, ?, ?, ?, ?, repeat('0', 64), repeat('0', 32), 'ENABLED' from product where product_key = ?",
                tenant, site, asset, "t" + tenant + "-" + label, "设备 " + label, productKey);
    }

    /** 新建租户成员并整体替换其绑定，返回令牌。 */
    private String member(String bindingsJson) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private void customRole(String key, String name, String permissions) throws Exception {
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleKey\":\"%s\",\"name\":\"%s\",\"scopeMask\":\"PROJECT,SITE\",\"permissions\":[%s]}"
                        .formatted(key, name, permissions))).andExpect(status().is2xxSuccessful());
    }

    private Map<String, Object> treeBody(String token) throws Exception {
        String body = mvc.perform(get("/api/v1/organization/tree").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readValue(body, new TypeReference<>() {
        });
    }

    @Test
    void siteOnlyUserGetsPlaceholderProject() throws Exception {
        String viewer = member("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(pa, a1));
        Map<String, Object> tree = treeBody(viewer);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> roots = (List<Map<String, Object>>) tree.get("nodes");
        assertThat(roots).extracting(n -> n.get("code")).containsExactly(pa);
        Map<String, Object> project = roots.get(0);
        assertThat(project).containsEntry("accessible", false).containsEntry("name", "项目甲")
                .containsEntry("deviceCount", null).containsEntry("directDeviceCount", null)
                .containsEntry("status", null).containsEntry("isDefault", null);
        assertThat(childCodes(project)).containsExactly(a1);
        assertThat(node(tree, "SITE", a1)).containsEntry("accessible", true).containsEntry("deviceCount", 2)
                .containsEntry("directDeviceCount", 1);
        assertThat(node(tree, "ASSET", assetX)).containsEntry("deviceCount", 1);
        assertThat(node(tree, "SITE", a2)).isNull();
        assertThat(node(tree, "ASSET", assetY)).isNull();
        assertThat(tree.get("nodeCount")).isEqualTo(3);
    }

    @Test
    void projectGrantProjectIsAccessible() throws Exception {
        String viewer = member("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]".formatted(pa));
        Map<String, Object> tree = treeBody(viewer);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> roots = (List<Map<String, Object>>) tree.get("nodes");
        assertThat(roots).extracting(n -> n.get("code")).containsExactly(pa);
        assertThat(roots.get(0)).containsEntry("accessible", true).containsEntry("deviceCount", 3)
                .containsEntry("directDeviceCount", 0);
        assertThat(childCodes(roots.get(0))).containsExactlyInAnyOrder(a1, a2);
        assertThat(node(tree, "PROJECT", pb)).isNull();
        assertThat(node(tree, "SITE", b1)).isNull();
        // 租户所有者看到全部项目（含默认项目），无占位
        Map<String, Object> full = treeBody(admin);
        assertThat(node(full, "PROJECT", pb)).containsEntry("accessible", true).containsEntry("deviceCount", 1);
        assertThat(node(full, "PROJECT", "default")).containsEntry("accessible", true);
        assertThat(full.get("nodeCount")).isEqualTo(9);
    }

    @Test
    void devicesOutsideDeviceReadNotCounted() throws Exception {
        // 项目甲上能看组织但不能看设备；只在甲二站有 device.read
        customRole("CUSTOM_ORG_VIEW", "组织只读", "\"project.read\",\"site.read\",\"asset.read\"");
        String user = member("""
                [{"roleKey":"CUSTOM_ORG_VIEW","scopeType":"PROJECT","projectCode":"%s"},
                 {"roleKey":"VIEWER","scopeType":"SITE","projectCode":"%s","siteCode":"%s"}]
                """.formatted(pa, pa, a2));
        Map<String, Object> tree = treeBody(user);
        assertThat(node(tree, "PROJECT", pa)).containsEntry("accessible", true).containsEntry("deviceCount", 1);
        assertThat(node(tree, "SITE", a1)).containsEntry("deviceCount", 0).containsEntry("directDeviceCount", 0);
        assertThat(node(tree, "ASSET", assetX)).containsEntry("deviceCount", 0);
        assertThat(node(tree, "SITE", a2)).containsEntry("deviceCount", 1).containsEntry("directDeviceCount", 1);
        assertThat(node(tree, "PROJECT", pb)).isNull();
    }

    @Test
    void orphanAssetOfInvisibleSiteOmitted() throws Exception {
        // 项目甲上只有 asset.read（两个站点的资产都可见），站点只看得到甲一站
        customRole("CUSTOM_ASSET_VIEW", "资产只读", "\"asset.read\"");
        String user = member("""
                [{"roleKey":"CUSTOM_ASSET_VIEW","scopeType":"PROJECT","projectCode":"%s"},
                 {"roleKey":"VIEWER","scopeType":"SITE","projectCode":"%s","siteCode":"%s"}]
                """.formatted(pa, pa, a1));
        Map<String, Object> tree = treeBody(user);
        assertThat(node(tree, "PROJECT", pa)).containsEntry("accessible", false).containsEntry("status", null)
                .containsEntry("isDefault", null).containsEntry("deviceCount", null);
        assertThat(node(tree, "ASSET", assetX)).isNotNull();
        assertThat(node(tree, "SITE", a2)).isNull();
        assertThat(node(tree, "ASSET", assetY)).isNull();
        assertThat(tree.get("nodeCount")).isEqualTo(3);
    }

    /** 范围外与不存在的站点：写操作与按编码筛选的 code、detail（编码除外）两两相同，中英文都不泄露存在性（国际化 A）。 */
    @Test
    void outOfScopeAndMissingIdentical() throws Exception {
        // 项目甲上持有站点读写与 device.read：请求走到服务层，范围外的站点由 SQL 范围过滤后按「不存在」处理
        customRole("CUSTOM_SITE_ADMIN", "站点管理", "\"site.read\",\"site.manage\",\"project.read\",\"device.read\"");
        String manager = member("[{\"roleKey\":\"CUSTOM_SITE_ADMIN\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]"
                .formatted(pa));
        String missing = unique("s");
        for (String lang : List.of("zh-CN", "en")) {
            for (String kind : List.of("delete", "put", "stats")) {
                String first = errorBody(manager, b1, lang, kind);
                String second = errorBody(manager, missing, lang, kind);
                assertThat((String) JsonPath.read(first, "$.code"))
                        .isEqualTo("stats".equals(kind) ? "ORGANIZATION_NOT_FOUND" : "SITE_NOT_FOUND")
                        .isEqualTo(JsonPath.read(second, "$.code"));
                assertThat(((String) JsonPath.read(first, "$.detail")).replace(b1, "{code}"))
                        .isEqualTo(((String) JsonPath.read(second, "$.detail")).replace(missing, "{code}"));
            }
        }
    }

    private String errorBody(String token, String siteCode, String lang, String kind) throws Exception {
        var req = switch (kind) {
            case "delete" -> delete("/api/v1/sites/{c}", siteCode);
            case "put" -> put("/api/v1/sites/{c}", siteCode).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"code\":\"%s\",\"name\":\"改名\",\"projectCode\":\"%s\",\"timezone\":\"UTC\",\"status\":\"ACTIVE\"}"
                            .formatted(siteCode, pa));
            default -> get("/api/v1/device-stats").param("siteCode", siteCode);
        };
        return mvc.perform(req.header(HttpHeaders.AUTHORIZATION, token).header(HttpHeaders.ACCEPT_LANGUAGE, lang))
                .andExpect(status().is4xxClientError()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }
}
