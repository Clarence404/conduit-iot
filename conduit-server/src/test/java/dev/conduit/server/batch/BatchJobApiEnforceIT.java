package dev.conduit.server.batch;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的批量任务（spec 6.5）：任务可见性与控制按任务范围（项目 / 站点 / 全租户）显式判断，范围外 404；
 * 圈选对象须在 batch.manage 范围内；运维人员只能看不能建；设备明细只列有 device.read 的设备。
 * <p>每个测试用独立租户：项目 PA（站点 A1、A2）、项目 PB（站点 B1），产品设备 a1(A1)、a2(A2)、b1(B1)。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class BatchJobApiEnforceIT extends IntegrationTestBase {

    private long tenant;
    private String admin;
    private String productKey;
    private String pa;
    private String pb;
    private long paId;
    private long pbId;
    private String a1;
    private long a1Id;
    private String a2;
    private long a2Id;
    private long b1Id;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("bje-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        pa = unique("p");
        pb = unique("p");
        paId = project(pa, "项目甲");
        pbId = project(pb, "项目乙");
        a1 = unique("s");
        a2 = unique("s");
        a1Id = site(paId, a1, "甲一站");
        a2Id = site(paId, a2, "甲二站");
        b1Id = site(pbId, unique("s"), "乙一站");
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '批量授权产品')", tenant, productKey);
        insertProperty(productKey, "powerLimit", "有功限值", "INT", "%", 0.0, 100.0, null, null);
        jdbc.update("update product_property set writable = true where product_id = (select id from product where product_key = ?)",
                productKey);
        device(a1Id, "a1");
        device(a2Id, "a2");
        device(b1Id, "b1");
    }

    private long project(String code, String name) {
        return jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, ?) returning id",
                Long.class, tenant, code, name);
    }

    private long site(long project, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, project, code, name);
    }

    private void device(long site, String label) {
        jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, ?, ?, ?, repeat('0', 64), repeat('0', 32), 'ENABLED' from product where product_key = ?",
                tenant, site, key(label), "设备 " + label, productKey);
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    /** 新建租户成员并整体替换其绑定，返回令牌。 */
    private String member(String bindingsJson) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private String projectRole(String role, String project) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]".formatted(role, project));
    }

    private ResultActions create(String token, String target) throws Exception {
        return mvc.perform(post("/api/v1/batch-jobs").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"name":"限值 80","type":"SET_DESIRED","productKey":"%s","target":%s,
                         "payload":{"desired":{"powerLimit":80}}}
                        """.formatted(productKey, target)));
    }

    private long createdId(String token, String target) throws Exception {
        return ((Number) JsonPath.read(create(token, target).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8), "$.id")).longValue();
    }

    private ResultActions preview(String token, String target) throws Exception {
        return mvc.perform(post("/api/v1/batch-jobs/preview").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"productKey\":\"%s\",\"target\":%s}".formatted(productKey, target)));
    }

    private ResultActions read(String token, String path, Object... args) throws Exception {
        return mvc.perform(get(path, args).header(HttpHeaders.AUTHORIZATION, token));
    }

    private ResultActions control(String token, long id, String action) throws Exception {
        return mvc.perform(post("/api/v1/batch-jobs/{id}/" + action, id).header(HttpHeaders.AUTHORIZATION, token));
    }

    private static int id(long value) {
        return (int) value;
    }

    @Test
    void batchScopeEnforced() throws Exception {
        long tenantWide = createdId(admin, "null");
        long onPb = createdId(admin, "{\"projectCode\":\"%s\"}".formatted(pb));
        long onA1 = createdId(admin, "{\"siteCode\":\"%s\"}".formatted(a1));

        String projectAdmin = projectRole("PROJECT_ADMIN", pa);
        // 圈选：全租户与别的项目 404，本项目可预览、可创建
        preview(projectAdmin, "null").andExpect(status().isNotFound());
        preview(projectAdmin, "{\"projectId\":%d}".formatted(pbId)).andExpect(status().isNotFound());
        preview(projectAdmin, "{\"siteId\":%d}".formatted(b1Id)).andExpect(status().isNotFound());
        create(projectAdmin, "null").andExpect(status().isNotFound());
        create(projectAdmin, "{\"projectCode\":\"%s\"}".formatted(pb)).andExpect(status().isNotFound());
        preview(projectAdmin, "{\"projectId\":%d}".formatted(paId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(2));
        long onPa = createdId(projectAdmin, "{\"projectCode\":\"%s\"}".formatted(pa));
        // 来源任务不在范围内同样 404
        create(projectAdmin, "{\"fromJobId\":%d}".formatted(onPb)).andExpect(status().isNotFound());

        // 可见性：只有本项目及其站点上的任务
        read(projectAdmin, "/api/v1/batch-jobs").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[*].id", containsInAnyOrder(id(onPa), id(onA1))));
        for (long hidden : List.of(tenantWide, onPb)) {
            read(projectAdmin, "/api/v1/batch-jobs/{id}", hidden).andExpect(status().isNotFound());
            read(projectAdmin, "/api/v1/batch-jobs/{id}/items", hidden).andExpect(status().isNotFound());
            for (String action : List.of("pause", "cancel")) {
                control(projectAdmin, hidden, action).andExpect(status().isNotFound());
            }
        }
        assertThat(jdbc.queryForObject("select count(*) from batch_job where id in (?, ?) and state = 'RUNNING'",
                Integer.class, tenantWide, onPb)).isEqualTo(2);
        read(projectAdmin, "/api/v1/batch-jobs/{id}", onA1).andExpect(status().isOk())
                .andExpect(jsonPath("$.permissions", containsInAnyOrder("batch.read", "batch.manage")));
        control(projectAdmin, onA1, "pause").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PAUSED"));
        control(projectAdmin, onA1, "resume").andExpect(status().isOk());
        control(projectAdmin, onPa, "cancel").andExpect(status().isOk());

        // 租户所有者看得到全部
        read(admin, "/api/v1/batch-jobs").andExpect(jsonPath("$.total").value(4));

        // 站点级只读：只看站点范围的任务（项目范围的看不到）
        String siteViewer = member("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(pa, a1));
        read(siteViewer, "/api/v1/batch-jobs").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(onA1));
        read(siteViewer, "/api/v1/batch-jobs/{id}", onPa).andExpect(status().isNotFound());
        String otherSiteViewer = member("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(pa, a2));
        read(otherSiteViewer, "/api/v1/batch-jobs").andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void operatorCanReadButNotCreateOrControl() throws Exception {
        long onPa = createdId(admin, "{\"projectId\":%d}".formatted(paId));
        String operator = projectRole("OPERATOR", pa);
        read(operator, "/api/v1/batch-jobs").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        read(operator, "/api/v1/batch-jobs/{id}", onPa).andExpect(status().isOk())
                .andExpect(jsonPath("$.permissions", containsInAnyOrder("batch.read")))
                .andExpect(jsonPath("$.permissions", not(hasItem("batch.manage"))));
        read(operator, "/api/v1/batch-jobs/{id}/items", onPa).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2));
        create(operator, "{\"projectId\":%d}".formatted(paId)).andExpect(status().isForbidden());
        preview(operator, "{\"projectId\":%d}".formatted(paId)).andExpect(status().isForbidden());
        for (String action : List.of("pause", "resume", "cancel")) {
            control(operator, onPa, action).andExpect(status().isNotFound());
        }
        assertThat(jdbc.queryForObject("select state from batch_job where id = ?", String.class, onPa)).isEqualTo("RUNNING");
    }

    @Test
    void itemsListOnlyDevicesWithDeviceRead() throws Exception {
        long onPa = createdId(admin, "{\"projectId\":%d}".formatted(paId));
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleKey\":\"CUSTOM_BATCH_VIEW\",\"name\":\"批量任务只读\",\"scopeMask\":\"PROJECT,SITE\","
                        + "\"permissions\":[\"batch.read\"]}")).andExpect(status().is2xxSuccessful());
        // 项目上只能看任务，设备只在 A1 可读
        String user = member("""
                [{"roleKey":"CUSTOM_BATCH_VIEW","scopeType":"PROJECT","projectCode":"%s"},
                 {"roleKey":"VIEWER","scopeType":"SITE","projectCode":"%s","siteCode":"%s"}]
                """.formatted(pa, pa, a1));
        read(user, "/api/v1/batch-jobs/{id}", onPa).andExpect(status().isOk()).andExpect(jsonPath("$.counts.total").value(2));
        read(user, "/api/v1/batch-jobs/{id}/items", onPa).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].deviceKey").value(key("a1")));
        // 租户级 device.read：全部列出，含已删除的设备
        jdbc.update("delete from device where device_key = ?", key("a2"));
        read(admin, "/api/v1/batch-jobs/{id}/items", onPa).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[1].deviceKey").value(key("a2")))
                .andExpect(jsonPath("$.items[1].deviceDeleted").value(true));
    }

    /**
     * 终审 M1：自定义角色只有 batch.manage、没有 batch.read。控制操作按 batch.manage 判断可见（spec 6.5），
     * 生效后返回任务视图（200），而不是「已生效却 404」；没有 batch.read 仍看不到详情与列表。
     */
    @Test
    void manageWithoutReadControlsAndGetsView() throws Exception {
        long onPa = createdId(admin, "{\"projectId\":%d}".formatted(paId));
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleKey\":\"CUSTOM_BATCH_CTRL\",\"name\":\"批量任务控制（不可查看）\",\"scopeMask\":\"PROJECT,SITE\","
                        + "\"permissions\":[\"batch.manage\"]}")).andExpect(status().is2xxSuccessful());
        String user = projectRole("CUSTOM_BATCH_CTRL", pa);

        control(user, onPa, "pause").andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id(onPa)))
                .andExpect(jsonPath("$.state").value("PAUSED"))
                .andExpect(jsonPath("$.permissions", containsInAnyOrder("batch.manage")));
        control(user, onPa, "resume").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("RUNNING"));
        control(user, onPa, "cancel").andExpect(status().isOk()).andExpect(jsonPath("$.state").value("CANCELLED"));
        assertThat(jdbc.queryForObject("select state from batch_job where id = ?", String.class, onPa))
                .isEqualTo("CANCELLED");
        // 没有 batch.read：详情、列表仍不可见
        read(user, "/api/v1/batch-jobs/{id}", onPa).andExpect(status().isNotFound());
        read(user, "/api/v1/batch-jobs").andExpect(status().isForbidden());
    }

    private ResultActions createRotate(String token, String target) throws Exception {
        return mvc.perform(post("/api/v1/batch-jobs").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"name":"轮换密钥","type":"ROTATE_SECRET","productKey":"%s","target":%s,"payload":{}}
                        """.formatted(productKey, target)));
    }

    @Test
    void operatorCannotCreateRotateJob() throws Exception {
        // OPERATOR 有 device.secret.rotate 但没有 batch.manage：创建与预览都 403
        String operator = projectRole("OPERATOR", pa);
        createRotate(operator, "{\"projectId\":%d}".formatted(paId)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/batch-jobs/preview").header(HttpHeaders.AUTHORIZATION, operator)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productKey\":\"%s\",\"target\":{\"projectId\":%d},\"type\":\"ROTATE_SECRET\"}"
                                .formatted(productKey, paId)))
                .andExpect(status().isForbidden());
        // 管理员可以创建
        createRotate(admin, "{\"projectId\":%d}".formatted(paId)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.type").value("ROTATE_SECRET"));
    }

    @Test
    void operatorCannotCreateUpgradeJob() throws Exception {
        long pkg = jdbc.queryForObject("insert into ota_package (tenant_id, product_id, version, file_name, size_bytes, "
                + "sha256, created_by_name) select tenant_id, id, '2.0.0', 'fw.bin', 3, repeat('a', 64), '测试员' "
                + "from product where product_key = ? returning id", Long.class, productKey);
        String body = """
                {"name":"升级 2.0.0","type":"UPGRADE_FIRMWARE","productKey":"%s","target":{"projectId":%d},
                 "payload":{"packageId":%d}}
                """.formatted(productKey, paId, pkg);
        // OPERATOR 有 device.command 但没有 batch.manage：创建 403
        String operator = projectRole("OPERATOR", pa);
        mvc.perform(post("/api/v1/batch-jobs").header(HttpHeaders.AUTHORIZATION, operator)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        // 管理员可以创建，视图带目标版本
        mvc.perform(post("/api/v1/batch-jobs").header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.type").value("UPGRADE_FIRMWARE"))
                .andExpect(jsonPath("$.targetVersion").value("2.0.0"))
                .andExpect(jsonPath("$.counts.total").value(2));
    }

    @Test
    void rotatePreviewCountsOnlyDevicesWithSecretRotate() throws Exception {
        for (String role : List.of("CUSTOM_CMD_ONLY", "CUSTOM_ROTATE_ONLY")) {
            String permission = role.equals("CUSTOM_CMD_ONLY") ? "device.command" : "device.secret.rotate";
            mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"roleKey\":\"%s\",\"name\":\"%s\",\"scopeMask\":\"PROJECT,SITE\",\"permissions\":[\"%s\"]}"
                            .formatted(role, role, permission))).andExpect(status().is2xxSuccessful());
        }
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleKey\":\"CUSTOM_BATCH_MGR2\",\"name\":\"批量任务管理\",\"scopeMask\":\"PROJECT,SITE\","
                        + "\"permissions\":[\"batch.read\",\"batch.manage\"]}")).andExpect(status().is2xxSuccessful());
        // PA 上能管理批量任务；A1 只能下发指令，A2 只能轮换密钥
        String user = member("""
                [{"roleKey":"CUSTOM_BATCH_MGR2","scopeType":"PROJECT","projectCode":"%s"},
                 {"roleKey":"CUSTOM_CMD_ONLY","scopeType":"SITE","projectCode":"%s","siteCode":"%s"},
                 {"roleKey":"CUSTOM_ROTATE_ONLY","scopeType":"SITE","projectCode":"%s","siteCode":"%s"}]
                """.formatted(pa, pa, a1, pa, a2));
        String target = "{\"projectId\":%d}".formatted(paId);

        // 缺省类型按 device.command 统计
        preview(user, target).andExpect(status().isOk()).andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.sample[0].deviceKey").value(key("a1")));
        mvc.perform(post("/api/v1/batch-jobs/preview").header(HttpHeaders.AUTHORIZATION, user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productKey\":\"%s\",\"target\":%s,\"type\":\"ROTATE_SECRET\"}"
                                .formatted(productKey, target)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.sample[0].deviceKey").value(key("a2")));
        long id = ((Number) JsonPath.read(createRotate(user, target).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id")).longValue();
        assertThat(jdbc.queryForList("select device_key from batch_job_item where job_id = ?", String.class, id))
                .containsExactly(key("a2"));
    }

    @Test
    void targetsAreFilteredByDeviceCommand() throws Exception {
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleKey\":\"CUSTOM_BATCH_MGR\",\"name\":\"批量任务管理\",\"scopeMask\":\"PROJECT,SITE\","
                        + "\"permissions\":[\"batch.read\",\"batch.manage\"]}")).andExpect(status().is2xxSuccessful());
        // 在 PA 上能管理批量任务，但只在 A2 上能下发指令：圈整个 PA 只得到 a2
        String user = member("""
                [{"roleKey":"CUSTOM_BATCH_MGR","scopeType":"PROJECT","projectCode":"%s"},
                 {"roleKey":"OPERATOR","scopeType":"SITE","projectCode":"%s","siteCode":"%s"}]
                """.formatted(pa, pa, a2));
        preview(user, "{\"projectId\":%d}".formatted(paId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.sample[0].deviceKey").value(key("a2")));
        long id = createdId(user, "{\"projectCode\":\"%s\"}".formatted(pa));
        assertThat(jdbc.queryForList("select device_key from batch_job_item where job_id = ?", String.class, id))
                .containsExactly(key("a2"));
        // A1 上不能下发指令：圈 A1 得到 0 台
        preview(user, "{\"siteId\":%d}".formatted(a1Id)).andExpect(jsonPath("$.count").value(0));
        create(user, "{\"siteId\":%d}".formatted(a1Id)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("NO_TARGET_DEVICES"));
    }
}
