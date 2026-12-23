package dev.conduit.server.device;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下设备列表的范围筛选（V0.6-A spec 2.4、3.2）：组织对象按请求的 device.read 范围查询，
 * 看不到的编码与不存在同样 400 ORGANIZATION_NOT_FOUND；筛选结果仍只含调用者有 device.read 的设备。
 * <p>每个测试用独立租户：项目 PA（站点 A1、A2）、项目 PB（站点 B1）；A1 下资产 X。设备 a1（A1）、x（X）、a2（A2）、b1（B1）。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class DeviceScopeFilterEnforceIT extends IntegrationTestBase {

    private long tenant;
    private String admin;
    private String productKey;
    private String pa;
    private String pb;
    private String a1;
    private String a2;
    private String assetX;
    private String assetY;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("dse-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        // 首次访问使旧租户管理员被接管为兼容 OWNER（与其他 enforce 测试相同）
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '范围授权产品')", tenant, productKey);
        pa = unique("p");
        pb = unique("p");
        long paId = project(pa, "项目甲");
        long pbId = project(pb, "项目乙");
        a1 = unique("s");
        a2 = unique("s");
        long a1Id = site(paId, a1, "甲一站");
        long a2Id = site(paId, a2, "甲二站");
        long b1Id = site(pbId, unique("s"), "乙一站");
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
                tenant, site, asset, key(label), "设备 " + label, productKey);
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    private List<String> keys(String... labels) {
        return java.util.Arrays.stream(labels).map(this::key).toList();
    }

    /** 新建租户成员并整体替换其绑定，返回令牌。 */
    private String member(String bindingsJson) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private String siteViewer(String project, String site) throws Exception {
        return member("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(project, site));
    }

    private ResultActions list(String token, String... kv) throws Exception {
        var req = get("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, token).param("size", "100");
        for (int i = 0; i < kv.length; i += 2) {
            req.param(kv[i], kv[i + 1]);
        }
        return mvc.perform(req);
    }

    private List<String> listed(String token, String... kv) throws Exception {
        String body = list(token, kv).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, "$.items[*].deviceKey");
    }

    @Test
    void siteUserFilteringOtherSiteIsNotFound() throws Exception {
        String viewer = siteViewer(pa, a1);
        assertThat(listed(viewer, "siteCode", a1)).containsExactlyInAnyOrderElementsOf(keys("a1", "x"));
        assertThat(listed(viewer, "assetCode", assetX)).containsExactly(key("x"));
        // 同项目的另一站点、其资产、别的项目：与不存在同样 400
        for (String[] filter : List.of(new String[]{"siteCode", a2}, new String[]{"assetCode", assetY},
                new String[]{"projectCode", pb}, new String[]{"siteCode", "no-such-site"})) {
            list(viewer, filter).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("ORGANIZATION_NOT_FOUND"));
        }
        // 租户所有者看得到另一站点
        assertThat(listed(admin, "siteCode", a2)).containsExactly(key("a2"));
    }

    @Test
    void projectFilterLimitedToGrantedDevices() throws Exception {
        // 站点级用户按其站点所属项目筛选：只列出自己站点上的设备
        String viewer = siteViewer(pa, a1);
        assertThat(listed(viewer, "projectCode", pa)).containsExactlyInAnyOrderElementsOf(keys("a1", "x"));
        list(viewer, "projectCode", pa).andExpect(jsonPath("$.total").value(2));
        // 项目级用户看到整个项目，不含别的项目
        String projectViewer = member("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]"
                .formatted(pa));
        assertThat(listed(projectViewer, "projectCode", pa)).containsExactlyInAnyOrderElementsOf(keys("a1", "x", "a2"));
        list(projectViewer, "projectCode", pb).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ORGANIZATION_NOT_FOUND"));
        // 租户所有者
        assertThat(listed(admin, "projectCode", pa)).containsExactlyInAnyOrderElementsOf(keys("a1", "x", "a2"));
    }

    /** 范围设备统计（V0.6-A spec 4.2）同样按 device.read 范围：看不到的站点 400，看得到的只计授权设备。 */
    @Test
    void deviceStatsLimitedToGrantedDevices() throws Exception {
        String viewer = siteViewer(pa, a1);
        for (String[] filter : List.of(new String[]{"siteCode", a2}, new String[]{"projectCode", pb})) {
            mvc.perform(get("/api/v1/device-stats").header(HttpHeaders.AUTHORIZATION, viewer).param(filter[0], filter[1]))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ORGANIZATION_NOT_FOUND"));
        }
        mvc.perform(get("/api/v1/device-stats").header(HttpHeaders.AUTHORIZATION, viewer).param("siteCode", a1))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.enabled").value(2)).andExpect(jsonPath("$.online").value(0))
                .andExpect(jsonPath("$.offline").value(2));
        // 项目与全租户：只数自己站点上的设备
        mvc.perform(get("/api/v1/device-stats").header(HttpHeaders.AUTHORIZATION, viewer).param("projectCode", pa))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2));
        mvc.perform(get("/api/v1/device-stats").header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2));
        // 租户所有者看到整个项目与全租户
        mvc.perform(get("/api/v1/device-stats").header(HttpHeaders.AUTHORIZATION, admin).param("projectCode", pa))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(3));
        mvc.perform(get("/api/v1/device-stats").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(4));
    }

    /** 范围外与不存在的设备：读、写的 code 与 detail（Key 除外）两两相同，中英文都不泄露存在性（国际化 A）。 */
    @Test
    void outOfScopeAndMissingIdentical() throws Exception {
        String manager = member("[{\"roleKey\":\"PROJECT_ADMIN\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]"
                .formatted(pa));
        String outOfScope = key("b1");
        String missing = key("zz");
        for (String lang : List.of("zh-CN", "en")) {
            for (boolean write : new boolean[]{false, true}) {
                String first = notFoundBody(manager, outOfScope, lang, write);
                String second = notFoundBody(manager, missing, lang, write);
                assertThat((String) JsonPath.read(first, "$.code")).isEqualTo("DEVICE_NOT_FOUND")
                        .isEqualTo(JsonPath.read(second, "$.code"));
                assertThat(((String) JsonPath.read(first, "$.detail")).replace(outOfScope, "{key}"))
                        .isEqualTo(((String) JsonPath.read(second, "$.detail")).replace(missing, "{key}"));
            }
        }
    }

    private String notFoundBody(String token, String deviceKey, String lang, boolean write) throws Exception {
        var req = write ? put("/api/v1/devices/{k}", deviceKey).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"改名\",\"status\":\"ENABLED\"}") : get("/api/v1/devices/{k}", deviceKey);
        return mvc.perform(req.header(HttpHeaders.AUTHORIZATION, token).header(HttpHeaders.ACCEPT_LANGUAGE, lang))
                .andExpect(status().isNotFound()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }
}
