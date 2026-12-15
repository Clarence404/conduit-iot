package dev.conduit.server.device;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 设备列表的项目 / 站点 / 资产筛选（V0.6-A spec 3.2，shadow 授权模式）：站点含其下全部资产的设备，资产缺省含后代，
 * includeDescendants=false 只列直接挂在资产上的设备；范围参数至多一个；编码不存在 400；与其他筛选组合；视图带站点与资产。
 * <p>每个测试用独立租户：项目 P1（站点 S1、S2）、项目 P2（站点 S3）；S1 下资产链 A → A1 → A2。
 * 设备：s1（S1 直挂）、a（A）、a1（A1）、a2（A2）、s2（S2）、s3（S3）。
 */
class DeviceScopeFilterIT extends IntegrationTestBase {

    @Autowired
    PresenceStore presence;

    private long tenant;
    private String admin;
    private String productKey;
    private String p1;
    private String s1;
    private String assetA;
    private String assetA1;
    private final List<String> deviceKeys = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("dsf-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '范围筛选产品')", tenant, productKey);
        p1 = unique("p");
        long p1Id = project(p1, "西北光伏示范电站");
        long p2Id = project(unique("p"), "华东储能项目");
        s1 = unique("s");
        long s1Id = site(p1Id, s1, "西北光伏东区");
        long s2Id = site(p1Id, unique("s"), "西北光伏西区");
        long s3Id = site(p2Id, unique("s"), "华东储能一号站");
        assetA = unique("a");
        assetA1 = unique("a");
        long aId = asset(s1Id, null, assetA, "东区设备区");
        long a1Id = asset(s1Id, aId, assetA1, "1号光伏阵列");
        long a2Id = asset(s1Id, a1Id, unique("a"), "1号汇流箱");
        device(s1Id, null, "s1", "东区气象站");
        device(s1Id, aId, "a", "设备区电表");
        device(s1Id, a1Id, "a1", "1号阵列 逆变器1");
        device(s1Id, a2Id, "a2", "1号汇流箱 采集器");
        device(s2Id, null, "s2", "西区气象站");
        device(s3Id, null, "s3", "储能一号站 电表");
    }

    @AfterEach
    void cleanUp() {
        for (String dk : deviceKeys) {
            redis.delete(PresenceStore.key(dk));
        }
        jdbc.update("delete from device where tenant_id = ?", tenant);
        // 自引用外键为 NO ACTION，在语句结束时检查：一条语句删掉整棵树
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

    private long asset(long site, Long parent, String code, String name) {
        return jdbc.queryForObject("insert into asset (tenant_id, site_id, parent_id, code, name, type) "
                + "values (?, ?, ?, ?, ?, 'AREA') returning id", Long.class, tenant, site, parent, code, name);
    }

    private void device(long site, Long asset, String label, String name) {
        jdbc.update("insert into device (tenant_id, product_id, site_id, asset_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, ?, ?, ?, ?, repeat('0', 64), repeat('0', 32), 'ENABLED' from product where product_key = ?",
                tenant, site, asset, key(label), name, productKey);
        deviceKeys.add(key(label));
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    private List<String> keys(String... labels) {
        return java.util.Arrays.stream(labels).map(this::key).toList();
    }

    private ResultActions list(String... kv) throws Exception {
        var req = get("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, admin);
        boolean sized = false;
        for (int i = 0; i < kv.length; i += 2) {
            req.param(kv[i], kv[i + 1]);
            sized |= kv[i].equals("size");
        }
        if (!sized) {
            req.param("size", "100");
        }
        return mvc.perform(req);
    }

    private List<String> listed(String... kv) throws Exception {
        String body = list(kv).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, "$.items[*].deviceKey");
    }

    @Test
    void filtersByProject() throws Exception {
        assertThat(listed("projectCode", p1)).containsExactlyInAnyOrderElementsOf(keys("s1", "a", "a1", "a2", "s2"));
    }

    @Test
    void filtersBySiteIncludingAllAssets() throws Exception {
        assertThat(listed("siteCode", s1)).containsExactlyInAnyOrderElementsOf(keys("s1", "a", "a1", "a2"));
        // includeDescendants 对站点没有意义：照样含全部资产的设备
        assertThat(listed("siteCode", s1, "includeDescendants", "false"))
                .containsExactlyInAnyOrderElementsOf(keys("s1", "a", "a1", "a2"));
    }

    @Test
    void assetIncludesDescendantsByDefault() throws Exception {
        assertThat(listed("assetCode", assetA)).containsExactlyInAnyOrderElementsOf(keys("a", "a1", "a2"));
        assertThat(listed("assetCode", assetA1)).containsExactlyInAnyOrderElementsOf(keys("a1", "a2"));
        assertThat(listed("assetCode", assetA, "includeDescendants", "true"))
                .containsExactlyInAnyOrderElementsOf(keys("a", "a1", "a2"));
    }

    @Test
    void assetDirectOnlyWhenIncludeDescendantsFalse() throws Exception {
        assertThat(listed("assetCode", assetA, "includeDescendants", "false")).containsExactly(key("a"));
        assertThat(listed("assetCode", assetA1, "includeDescendants", "false")).containsExactly(key("a1"));
    }

    @Test
    void twoScopeParamsRejected() throws Exception {
        list("siteCode", s1, "assetCode", assetA).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        list("projectCode", p1, "siteCode", s1).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_FILTER"));
    }

    @Test
    void unknownCodeRejected() throws Exception {
        for (String param : List.of("projectCode", "siteCode", "assetCode")) {
            list(param, "no-such-code").andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("ORGANIZATION_NOT_FOUND"));
        }
        // 其他租户的站点编码同样查不到
        long other = createTenant("dsf-");
        String foreign = unique("s");
        long otherProject = jdbc.queryForObject("select id from project where tenant_id = ? and is_default", Long.class, other);
        jdbc.update("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '别的租户站点')", other, otherProject, foreign);
        list("siteCode", foreign).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ORGANIZATION_NOT_FOUND"));
        // 非法的 includeDescendants
        list("assetCode", assetA, "includeDescendants", "maybe").andExpect(status().isBadRequest());
    }

    @Test
    void combinesWithKeywordAndOnline() throws Exception {
        presence.apply(key("a1"), true, 1000, "ip");
        presence.apply(key("s1"), true, 1000, "ip");
        presence.apply(key("s2"), true, 1000, "ip");
        assertThat(listed("siteCode", s1, "online", "true")).containsExactlyInAnyOrderElementsOf(keys("a1", "s1"));
        assertThat(listed("siteCode", s1, "keyword", "逆变器")).containsExactly(key("a1"));
        assertThat(listed("assetCode", assetA, "online", "true", "keyword", "阵列")).containsExactly(key("a1"));
        assertThat(listed("projectCode", p1, "online", "false"))
                .containsExactlyInAnyOrderElementsOf(keys("a", "a2"));
        // 分页与 total 也在范围内计算
        list("siteCode", s1, "size", "2").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(4));
    }

    @Test
    void sortsByNameWithinScopeAndOnlineFilter() throws Exception {
        // 用 ASCII 名称，排序不受数据库排序规则影响；a 与 a1 同名，按 deviceKey 兜底
        jdbc.update("update device set name = ? where device_key = ?", "C 东区气象站", key("s1"));
        jdbc.update("update device set name = ? where device_key = ?", "B 电表", key("a"));
        jdbc.update("update device set name = ? where device_key = ?", "B 电表", key("a1"));
        jdbc.update("update device set name = ? where device_key = ?", "A 采集器", key("a2"));
        assertThat(listed("siteCode", s1, "sort", "name")).containsExactly(key("a2"), key("a"), key("a1"), key("s1"));
        // 分页取前 N 台按名称
        assertThat(listed("siteCode", s1, "sort", "name", "size", "2")).containsExactly(key("a2"), key("a"));
        // 内存路径（online）沿用同一顺序
        presence.apply(key("s1"), true, 1000, "ip");
        presence.apply(key("a1"), true, 1000, "ip");
        presence.apply(key("a2"), true, 1000, "ip");
        assertThat(listed("siteCode", s1, "online", "true", "sort", "name")).containsExactly(key("a2"), key("a1"), key("s1"));
        // 缺省仍按 id 倒序（最后插入的在前）
        assertThat(listed("siteCode", s1)).containsExactly(key("a2"), key("a1"), key("a"), key("s1"));
        list("sort", "id").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_FILTER"));
    }

    @Test
    void viewCarriesSiteAndAsset() throws Exception {
        String body = list("siteCode", s1).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        List<Map<String, Object>> items = JsonPath.read(body, "$.items");
        Map<String, Object> direct = items.stream().filter(i -> key("s1").equals(i.get("deviceKey"))).findFirst().orElseThrow();
        assertThat(direct).containsEntry("siteCode", s1).containsEntry("siteName", "西北光伏东区")
                .containsEntry("assetCode", null).containsEntry("assetName", null);
        Map<String, Object> onAsset = items.stream().filter(i -> key("a1").equals(i.get("deviceKey"))).findFirst().orElseThrow();
        assertThat(onAsset).containsEntry("siteCode", s1).containsEntry("assetCode", assetA1)
                .containsEntry("assetName", "1号光伏阵列");
        // 单台详情同样带站点与资产
        mvc.perform(get("/api/v1/devices/{k}", key("a1")).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.siteName").value("西北光伏东区"))
                .andExpect(jsonPath("$.assetCode").value(assetA1));
    }
}
