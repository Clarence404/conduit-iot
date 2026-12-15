package dev.conduit.server.organization;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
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
 * 组织树接口 {@code GET /api/v1/organization/tree}（V0.6-A spec 3.1，shadow 授权模式）：后代计数跨 8 层资产累加、
 * 站点直接设备只算不挂资产的设备、停用与退役设备计入、可见节点超过上限 400、只读用户看到本租户整棵树。
 * <p>每个测试用独立租户：默认项目 / 默认站点之外，项目 P（站点 S）。
 */
class OrganizationTreeIT extends IntegrationTestBase {

    @Autowired
    ObjectMapper json;

    @Autowired
    OrganizationTreeService treeService;

    private long tenant;
    private String admin;
    private String productKey;
    private String projectCode;
    private long projectId;
    private String siteCode;
    private long siteId;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("otr-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '组织树产品')", tenant, productKey);
        projectCode = unique("p");
        projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '西北光伏示范电站') returning id",
                Long.class, tenant, projectCode);
        siteCode = unique("s");
        siteId = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '西北光伏东区') returning id",
                Long.class, tenant, projectId, siteCode);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from asset where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private long asset(Long parent, String code, String name) {
        return jdbc.queryForObject("insert into asset (tenant_id, site_id, parent_id, code, name, type) "
                + "values (?, ?, ?, ?, ?, 'AREA') returning id", Long.class, tenant, siteId, parent, code, name);
    }

    private void device(Long asset, String label, String status) {
        jdbc.update("insert into device (tenant_id, product_id, site_id, asset_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, ?, ?, ?, ?, repeat('0', 64), repeat('0', 32), ? from product where product_key = ?",
                tenant, siteId, asset, "t" + tenant + "-" + label, "设备 " + label, status, productKey);
    }

    private ResultActions tree(String token) throws Exception {
        return mvc.perform(get("/api/v1/organization/tree").header(HttpHeaders.AUTHORIZATION, token));
    }

    private Map<String, Object> treeBody(String token) throws Exception {
        String body = tree(token).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return json.readValue(body, new TypeReference<>() {
        });
    }

    /** 在整棵树中按 type + code 找节点（深度优先）；找不到返回 null。 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> node(Map<String, Object> tree, String type, String code) {
        List<Map<String, Object>> stack = new ArrayList<>((List<Map<String, Object>>) tree.get("nodes"));
        while (!stack.isEmpty()) {
            Map<String, Object> n = stack.remove(stack.size() - 1);
            if (type.equals(n.get("type")) && code.equals(n.get("code"))) {
                return n;
            }
            stack.addAll((List<Map<String, Object>>) n.get("children"));
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    static List<String> childCodes(Map<String, Object> node) {
        return ((List<Map<String, Object>>) node.get("children")).stream().map(c -> (String) c.get("code")).toList();
    }

    @Test
    void countsIncludeDescendantsAcrossEightLevels() throws Exception {
        // 资产链 L1 → … → L8，每层挂 1 台设备；站点另直挂 1 台
        List<String> codes = new ArrayList<>();
        Long parent = null;
        for (int level = 1; level <= 8; level++) {
            String code = unique("a");
            parent = asset(parent, code, "第" + level + "层资产");
            codes.add(code);
            device(parent, "l" + level, "ENABLED");
        }
        device(null, "direct", "ENABLED");

        Map<String, Object> tree = treeBody(admin);
        Map<String, Object> project = node(tree, "PROJECT", projectCode);
        assertThat(project).containsEntry("accessible", true).containsEntry("deviceCount", 9)
                .containsEntry("directDeviceCount", 0).containsEntry("isDefault", false).containsEntry("status", "ACTIVE");
        Map<String, Object> site = node(tree, "SITE", siteCode);
        assertThat(site).containsEntry("deviceCount", 9).containsEntry("directDeviceCount", 1);
        assertThat(childCodes(site)).containsExactly(codes.get(0));
        for (int level = 1; level <= 8; level++) {
            Map<String, Object> a = node(tree, "ASSET", codes.get(level - 1));
            assertThat(a).as("L" + level).containsEntry("deviceCount", 9 - level).containsEntry("directDeviceCount", 1)
                    .containsEntry("assetType", "AREA").containsEntry("accessible", true);
            // 嵌套：第 n 层的唯一子节点是第 n+1 层
            assertThat(childCodes(a)).containsExactlyElementsOf(level < 8 ? List.of(codes.get(level)) : List.of());
        }
        // 默认项目 + P，默认站点 + S，8 个资产
        assertThat(tree.get("nodeCount")).isEqualTo(12);
    }

    @Test
    void siteDirectCountIsAssetlessDevices() throws Exception {
        String areaCode = unique("a");
        long area = asset(null, areaCode, "设备区");
        device(null, "d1", "ENABLED");
        device(null, "d2", "ENABLED");
        device(area, "d3", "ENABLED");

        Map<String, Object> tree = treeBody(admin);
        assertThat(node(tree, "SITE", siteCode)).containsEntry("deviceCount", 3).containsEntry("directDeviceCount", 2);
        assertThat(node(tree, "ASSET", areaCode)).containsEntry("deviceCount", 1).containsEntry("directDeviceCount", 1);
        // 默认站点没有设备
        Map<String, Object> defaultSite = node(tree, "SITE", "default");
        assertThat(defaultSite).containsEntry("deviceCount", 0).containsEntry("directDeviceCount", 0)
                .containsEntry("isDefault", true);
    }

    @Test
    void disabledAndRetiredCounted() throws Exception {
        String areaCode = unique("a");
        long area = asset(null, areaCode, "设备区");
        device(area, "on", "ENABLED");
        device(area, "off", "DISABLED");
        device(null, "gone", "RETIRED");

        Map<String, Object> tree = treeBody(admin);
        assertThat(node(tree, "ASSET", areaCode)).containsEntry("deviceCount", 2);
        assertThat(node(tree, "SITE", siteCode)).containsEntry("deviceCount", 3).containsEntry("directDeviceCount", 1);
        assertThat(node(tree, "PROJECT", projectCode)).containsEntry("deviceCount", 3);
    }

    @Test
    void treeTooLargeRejected() throws Exception {
        Long parent = null;
        for (int level = 1; level <= 4; level++) {
            parent = asset(parent, unique("a"), "第" + level + "层资产");
        }
        // 2 个项目 + 2 个站点 + 4 个资产 = 8 个可见节点
        Object original = ReflectionTestUtils.getField(treeService, "maxNodes");
        try {
            ReflectionTestUtils.setField(treeService, "maxNodes", 5);
            tree(admin).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("TREE_TOO_LARGE"));
            // 恰好等于上限放行
            ReflectionTestUtils.setField(treeService, "maxNodes", 8);
            tree(admin).andExpect(status().isOk()).andExpect(jsonPath("$.nodeCount").value(8));
            ReflectionTestUtils.setField(treeService, "maxNodes", 7);
            tree(admin).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("TREE_TOO_LARGE"));
        } finally {
            ReflectionTestUtils.setField(treeService, "maxNodes", original);
        }
    }

    @Test
    void shadowViewerSeesWholeTenant() throws Exception {
        String viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        String areaCode = unique("a");
        long area = asset(null, areaCode, "设备区");
        device(area, "v1", "ENABLED");
        // 别的租户的组织对象不出现
        long other = createTenant("otr-");
        String foreignProject = unique("p");
        jdbc.update("insert into project (tenant_id, code, name) values (?, ?, '别的租户项目')", other, foreignProject);

        Map<String, Object> tree = treeBody(viewer);
        assertThat(node(tree, "PROJECT", projectCode)).containsEntry("accessible", true).containsEntry("deviceCount", 1);
        assertThat(node(tree, "PROJECT", "default")).containsEntry("accessible", true).containsEntry("isDefault", true);
        assertThat(node(tree, "ASSET", areaCode)).containsEntry("deviceCount", 1);
        assertThat(node(tree, "PROJECT", foreignProject)).isNull();
        assertThat(tree.get("nodeCount")).isEqualTo(5);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> roots = (List<Map<String, Object>>) tree.get("nodes");
        assertThat(roots).extracting(n -> n.get("type")).containsOnly("PROJECT");
    }
}
