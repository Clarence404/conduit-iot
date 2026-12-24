package dev.conduit.server.batch;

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
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批量任务接口（shadow 授权模式，旧路径矩阵）：创建与各错误码、预览、列表筛选、暂停 / 继续 / 取消与状态冲突、
 * 无执行者时取消收尾、只读身份只能看、跨租户 404、代入创建记 impersonated。
 * <p>上限调小（目标 5 台、每租户活跃任务 3 个）以便测试 TOO_MANY_TARGETS / TOO_MANY_ACTIVE_JOBS。每个测试用独立租户，
 * 互不影响活跃任务计数。
 */
@SpringBootTest(properties = {"conduit.batch.max-targets=5", "conduit.batch.max-active-per-tenant=3"})
class BatchJobApiIT extends IntegrationTestBase {

    @Autowired
    PresenceStore presence;

    private long tenant;
    private String admin;
    private String viewer;
    private String productKey;
    private long project;
    private long site;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("bj-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        project = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '华东示范项目') returning id",
                Long.class, tenant, unique("p"));
        site = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '一号站') returning id",
                Long.class, tenant, project, unique("s"));
        productKey = product(tenant);
        for (String label : List.of("c", "a", "b")) {
            device(tenant, productKey, site, label, "ENABLED");
        }
        device(tenant, productKey, site, "z-off", "DISABLED");
        presence.apply(key(tenant, "a"), true, System.currentTimeMillis(), "10.0.0.1");
    }

    /** 产品：可写属性 powerLimit（INT 0～100）、只读属性 pac、服务 setValve(open: BOOL 必填)。 */
    private String product(long tenantId) {
        String pk = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '光伏逆变器（批量测试）')", tenantId, pk);
        insertProperty(pk, "powerLimit", "有功限值", "INT", "%", 0.0, 100.0, null, null);
        jdbc.update("update product_property set writable = true where identifier = 'powerLimit' "
                + "and product_id = (select id from product where product_key = ?)", pk);
        insertProperty(pk, "pac", "交流功率", "DOUBLE", "kW", null, null, 2, null);
        jdbc.update("insert into product_service (tenant_id, product_id, identifier, name, input_params, timeout_seconds) "
                        + "select tenant_id, id, 'setValve', '开关阀', cast(? as jsonb), 10 from product where product_key = ?",
                "[{\"identifier\":\"open\",\"name\":\"开阀\",\"dataType\":\"BOOL\",\"required\":true}]", pk);
        return pk;
    }

    private void device(long tenantId, String pk, long siteId, String label, String status) {
        jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, ?, ?, ?, repeat('0', 64), repeat('0', 32), ? from product where product_key = ?",
                tenantId, siteId, key(tenantId, label), "设备 " + label, status, pk);
    }

    private static String key(long tenantId, String label) {
        return "t" + tenantId + "-" + label;
    }

    private String body(String name, String type, String target, String payload, String extra) {
        return """
                {"name":"%s","type":"%s","productKey":"%s","target":%s,"payload":%s%s}
                """.formatted(name, type, productKey, target, payload, extra == null ? "" : "," + extra);
    }

    private String desired(int value) {
        return body("限值 " + value, "SET_DESIRED", "{\"siteId\":" + site + "}", "{\"desired\":{\"powerLimit\":" + value + "}}", null);
    }

    private ResultActions create(String token, String json) throws Exception {
        return mvc.perform(post("/api/v1/batch-jobs").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private long createdId(String token, String json) throws Exception {
        String response = create(token, json).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return ((Number) JsonPath.read(response, "$.id")).longValue();
    }

    private ResultActions control(String token, long id, String action) throws Exception {
        return mvc.perform(post("/api/v1/batch-jobs/{id}/" + action, id).header(HttpHeaders.AUTHORIZATION, token));
    }

    private List<Map<String, Object>> items(long id) {
        return jdbc.queryForList("select device_key, seq, state, reason from batch_job_item where job_id = ? order by seq", id);
    }

    @Test
    void createStartsRunningWithSnapshotItems() throws Exception {
        String response = create(admin, desired(80)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("RUNNING"))
                .andExpect(jsonPath("$.type").value("SET_DESIRED"))
                .andExpect(jsonPath("$.counts.total").value(3))
                .andExpect(jsonPath("$.counts.pending").value(3))
                .andExpect(jsonPath("$.rate").value(10))
                .andExpect(jsonPath("$.maxInFlight").value(100))
                .andExpect(jsonPath("$.failureThreshold").value(20))
                .andExpect(jsonPath("$.minSamplesForThreshold").value(10))
                .andExpect(jsonPath("$.payload.desired.powerLimit").value(80))
                .andExpect(jsonPath("$.target.type").value("SITE"))
                .andExpect(jsonPath("$.target.siteName").value("一号站"))
                .andExpect(jsonPath("$.target.projectName").value("华东示范项目"))
                .andExpect(jsonPath("$.impersonated").value(false))
                .andExpect(jsonPath("$.permissions").doesNotExist())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long id = ((Number) JsonPath.read(response, "$.id")).longValue();

        // 停用设备不在内；seq 按 device_key 排序
        assertThat(items(id)).extracting(r -> r.get("device_key"))
                .containsExactly(key(tenant, "a"), key(tenant, "b"), key(tenant, "c"));
        assertThat(items(id)).extracting(r -> ((Number) r.get("seq")).intValue()).containsExactly(1, 2, 3);
        assertThat(items(id)).allSatisfy(r -> assertThat(r.get("state")).isEqualTo("PENDING"));

        Map<String, Object> row = jdbc.queryForMap("select * from batch_job where id = ?", id);
        assertThat(row.get("scope_project_id")).isEqualTo(project);
        assertThat(row.get("scope_site_id")).isEqualTo(site);
        assertThat(row.get("started_at")).isNotNull();
        assertThat(row.get("run_as_user_id")).isEqualTo(row.get("created_by"));
        assertThat(jdbc.queryForObject("select tracking_until - deadline = interval '10 minutes' and "
                + "deadline - started_at = interval '24 hours' from batch_job where id = ?", Boolean.class, id)).isTrue();

        mvc.perform(get("/api/v1/batch-jobs/{id}", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.counts.total").value(3));
        mvc.perform(get("/api/v1/batch-jobs/{id}/items", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[0].deviceKey").value(key(tenant, "a")))
                .andExpect(jsonPath("$.items[0].deviceName").value("设备 a"))
                .andExpect(jsonPath("$.items[0].state").value("PENDING"));
        mvc.perform(get("/api/v1/batch-jobs/{id}/items?state=SUCCEEDED", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/v1/batch-jobs/{id}/items?state=BOGUS", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isBadRequest());

        // 调用服务：参数规范化，全租户圈选
        create(admin, body("自检", "INVOKE_SERVICE", "null", "{\"service\":\"setValve\",\"params\":{\"open\":true}}",
                "\"rate\":50,\"canarySize\":1,\"deadlineHours\":1"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.payload.service").value("setValve"))
                .andExpect(jsonPath("$.payload.params.open").value(true))
                .andExpect(jsonPath("$.target.type").value("TENANT"))
                .andExpect(jsonPath("$.rate").value(50))
                .andExpect(jsonPath("$.canarySize").value(1));
    }

    @Test
    void createValidationErrors() throws Exception {
        String site = "{\"siteId\":" + this.site + "}";
        create(admin, body("", "SET_DESIRED", site, "{\"desired\":{\"powerLimit\":80}}", null)).andExpect(status().isBadRequest());
        create(admin, body("x", "REBOOT", site, "{}", null)).andExpect(status().isBadRequest());
        create(admin, body("x", "SET_DESIRED", site, "{\"desired\":{\"powerLimit\":80}}", "\"rate\":101"))
                .andExpect(status().isBadRequest());
        create(admin, body("x", "SET_DESIRED", site, "{\"desired\":{\"powerLimit\":80}}", "\"deadlineHours\":73"))
                .andExpect(status().isBadRequest());
        create(admin, desired(80).replace(productKey, "pk-missing")).andExpect(status().isNotFound());
        create(admin, body("x", "SET_DESIRED", site, "{\"desired\":{\"pac\":1}}", null))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PROPERTY_NOT_WRITABLE"));
        create(admin, desired(101)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_PAYLOAD"));
        create(admin, body("x", "INVOKE_SERVICE", site, "{\"service\":\"reboot\"}", null))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SERVICE_NOT_FOUND"));
        create(admin, body("x", "INVOKE_SERVICE", site, "{\"service\":\"setValve\",\"params\":{}}", null))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_PAYLOAD"));
        create(admin, body("x", "SET_DESIRED", "{\"siteId\":" + this.site + ",\"projectId\":" + project + "}",
                "{\"desired\":{\"powerLimit\":80}}", null)).andExpect(status().isBadRequest());
        create(admin, body("x", "SET_DESIRED", "{\"siteId\":-5}", "{\"desired\":{\"powerLimit\":80}}", null))
                .andExpect(status().isNotFound());

        // 圈选为空：只有停用设备的站点
        long empty = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '空站') returning id",
                Long.class, tenant, project, unique("s"));
        device(tenant, productKey, empty, "off2", "DISABLED");
        create(admin, body("x", "SET_DESIRED", "{\"siteId\":" + empty + "}", "{\"desired\":{\"powerLimit\":80}}", null))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("NO_TARGET_DEVICES"));

        // 超过上限（测试配置 5 台）
        for (String label : List.of("d", "e", "f")) {
            device(tenant, productKey, this.site, label, "ENABLED");
        }
        create(admin, desired(80)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("TOO_MANY_TARGETS"));
        assertThat(jdbc.queryForObject("select count(*) from batch_job where tenant_id = ?", Integer.class, tenant)).isZero();
    }

    /**
     * 国际化 A（Review Focus 2）：基线返回 INVALID_PAYLOAD 的载荷错误仍为 INVALID_PAYLOAD——即使内部异常已有新码——
     * 中文 detail 与迁移前逐字相同，英文为对应翻译。
     */
    @Test
    void invalidPayloadCodeKept() throws Exception {
        String site = "{\"siteId\":" + this.site + "}";
        Map<String, String[]> cases = new java.util.LinkedHashMap<>();
        cases.put(desired(101), new String[] {"属性 powerLimit：不能大于 100",
                "Property powerLimit: must not be greater than 100"});
        cases.put(body("x", "INVOKE_SERVICE", site, "{\"service\":\"setValve\",\"params\":{}}", null),
                new String[] {"参数 open：必填", "Parameter open: required"});
        cases.put(body("x", "INVOKE_SERVICE", site, "{}", null),
                new String[] {"服务标识不能为空", "Service identifier is required"});
        cases.put(body("x", "SET_DESIRED", site, "{\"desired\":{\"powerLimit\":null}}", null),
                new String[] {"批量设期望值不能清除属性: powerLimit", "A batch job cannot clear desired values: powerLimit"});
        cases.put(body("x", "SET_DESIRED", site, "{\"desired\":{}}", null),
                new String[] {"desired 必须是非空的 JSON 对象", "desired must be a non-empty JSON object"});
        for (Map.Entry<String, String[]> c : cases.entrySet()) {
            create(admin, c.getKey()).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAYLOAD"))
                    .andExpect(jsonPath("$.detail").value(c.getValue()[0]));
            mvc.perform(post("/api/v1/batch-jobs").header(HttpHeaders.AUTHORIZATION, admin)
                            .header(HttpHeaders.ACCEPT_LANGUAGE, "en")
                            .contentType(MediaType.APPLICATION_JSON).content(c.getKey()))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAYLOAD"))
                    .andExpect(jsonPath("$.detail").value(c.getValue()[1]));
        }
        // 基线已有码的载荷错误照旧保留原码
        create(admin, body("x", "SET_DESIRED", site, "{\"desired\":{\"pac\":1}}", null))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PROPERTY_NOT_WRITABLE"))
                .andExpect(jsonPath("$.detail").value("属性不存在或不可写: pac"));
        create(admin, body("x", "INVOKE_SERVICE", site, "{\"service\":\"reboot\"}", null))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SERVICE_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value("服务不存在: reboot"));
        assertThat(jdbc.queryForObject("select count(*) from batch_job where tenant_id = ?", Integer.class, tenant)).isZero();
    }

    /** 终审 I2：圈选或请求体里拼错 / 不认识的字段一律 400，不会静默变成全租户圈选，也不建任务。 */
    @Test
    void unknownFieldsAreRejected() throws Exception {
        String payload = "{\"desired\":{\"powerLimit\":80}}";
        // 圈选字段拼错：{"project": …}、{"projectID": …}
        create(admin, body("x", "SET_DESIRED", "{\"project\":" + project + "}", payload, null))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        create(admin, body("x", "SET_DESIRED", "{\"projectID\":" + project + "}", payload, null))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        // 顶层字段拼错（"targets"）：同样 400，而不是当作没有圈选
        String misspelledTop = """
                {"name":"x","type":"SET_DESIRED","productKey":"%s","targets":{"siteId":%d},"payload":%s}
                """.formatted(productKey, site, payload);
        create(admin, misspelledTop).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        // 预览同样拒绝
        mvc.perform(post("/api/v1/batch-jobs/preview").header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productKey\":\"%s\",\"target\":{\"site\":%d}}".formatted(productKey, site)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        // 类型不符
        create(admin, body("x", "SET_DESIRED", "{\"siteId\":\"abc\"}", payload, null))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("select count(*) from batch_job where tenant_id = ?", Integer.class, tenant)).isZero();
        // 拼写正确时照常创建
        createdId(admin, desired(80));
    }

    @Test
    void activeJobLimitPerTenant() throws Exception {
        for (int i = 0; i < 3; i++) {
            createdId(admin, desired(80));
        }
        create(admin, desired(80)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TOO_MANY_ACTIVE_JOBS"));
        // 结束的任务不计入
        long first = jdbc.queryForObject("select min(id) from batch_job where tenant_id = ?", Long.class, tenant);
        control(admin, first, "cancel").andExpect(status().isOk());
        createdId(admin, desired(80));
    }

    @Test
    void pauseResumeCancelAndStateConflicts() throws Exception {
        long id = createdId(admin, desired(80));
        control(admin, id, "resume").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("JOB_STATE_CONFLICT"));
        control(admin, id, "pause").andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("PAUSED")).andExpect(jsonPath("$.pauseReason").value("MANUAL"));
        control(admin, id, "pause").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("JOB_STATE_CONFLICT"));

        // 模拟执行器已推进：1 台成功、1 台失败
        jdbc.update("update batch_job set pending_count = 1, succeeded_count = 1, failed_count = 1 where id = ?", id);
        String resumer = createUser(tenant, Roles.TENANT_ADMIN, false);
        control(bearer(login(resumer, TEST_PASSWORD)), id, "resume").andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("RUNNING"))
                .andExpect(jsonPath("$.pauseReason").doesNotExist())
                .andExpect(jsonPath("$.resumedByName").value(resumer));
        Map<String, Object> row = jdbc.queryForMap("select * from batch_job where id = ?", id);
        assertThat(row.get("run_as_user_id")).isEqualTo(userId(resumer));
        assertThat(row.get("resumed_by")).isEqualTo(userId(resumer));
        assertThat(row.get("resumed_at")).isNotNull();
        assertThat(row.get("threshold_base_succeeded")).isEqualTo(1);
        assertThat(row.get("threshold_base_failed")).isEqualTo(1);
        assertThat(row.get("threshold_base_unknown")).isEqualTo(0);
        jdbc.update("update batch_job set pending_count = 3, succeeded_count = 0, failed_count = 0 where id = ?", id);

        // 无执行者：取消直接收尾，未开始设备 SKIPPED(CANCELLED)
        control(admin, id, "cancel").andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CANCELLED"))
                .andExpect(jsonPath("$.counts.pending").value(0))
                .andExpect(jsonPath("$.counts.skipped").value(3))
                .andExpect(jsonPath("$.finishedAt").exists());
        assertThat(items(id)).allSatisfy(r -> {
            assertThat(r.get("state")).isEqualTo("SKIPPED");
            assertThat(r.get("reason")).isEqualTo("CANCELLED");
        });
        for (String action : List.of("cancel", "pause", "resume")) {
            control(admin, id, action).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("JOB_STATE_CONFLICT"));
        }
    }

    @Test
    void cancelKeepsRunningItemsAndDefersToLiveExecutor() throws Exception {
        long id = createdId(admin, desired(80));
        // 一台已下发
        jdbc.update("update batch_job_item set state = 'RUNNING', started_at = now() where job_id = ? and seq = 1", id);
        jdbc.update("update batch_job set pending_count = 2, running_count = 1 where id = ?", id);
        control(admin, id, "cancel").andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.running").value(1))
                .andExpect(jsonPath("$.counts.pending").value(0))
                .andExpect(jsonPath("$.counts.skipped").value(2));
        assertThat(items(id)).extracting(r -> r.get("state")).containsExactly("RUNNING", "SKIPPED", "SKIPPED");

        // 有存活执行者：只改状态，未开始的设备留给执行者收尾
        long leased = createdId(admin, desired(70));
        jdbc.update("update batch_job set lease_owner = 'other-instance', lease_until = ? where id = ?",
                OffsetDateTime.now().plusSeconds(30), leased);
        control(admin, leased, "cancel").andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CANCELLED"))
                .andExpect(jsonPath("$.counts.pending").value(3));
        assertThat(items(leased)).allSatisfy(r -> assertThat(r.get("state")).isEqualTo("PENDING"));

        // 租约已过期视为没有执行者
        long expired = createdId(admin, desired(60));
        jdbc.update("update batch_job set lease_owner = 'gone', lease_until = ? where id = ?",
                OffsetDateTime.now().minusSeconds(5), expired);
        control(admin, expired, "cancel").andExpect(status().isOk()).andExpect(jsonPath("$.counts.skipped").value(3));
    }

    @Test
    void previewCountsAndSamples() throws Exception {
        mvc.perform(post("/api/v1/batch-jobs/preview").header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productKey\":\"%s\",\"target\":{\"projectId\":%d}}".formatted(productKey, project)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(3))
                .andExpect(jsonPath("$.sample", hasSize(3)))
                .andExpect(jsonPath("$.sample[0].deviceKey").value(key(tenant, "a")))
                .andExpect(jsonPath("$.sample[0].online").value(true))
                .andExpect(jsonPath("$.sample[1].online").value(false));
        mvc.perform(post("/api/v1/batch-jobs/preview").header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"productKey\":\"pk-missing\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void listFiltersAndPaging() throws Exception {
        long desiredJob = createdId(admin, desired(80));
        long serviceJob = createdId(admin, body("自检", "INVOKE_SERVICE", "null", "{\"service\":\"setValve\",\"params\":{\"open\":false}}", null));
        control(admin, desiredJob, "pause").andExpect(status().isOk());
        mvc.perform(get("/api/v1/batch-jobs").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].id").value(serviceJob))
                .andExpect(jsonPath("$.items[0].productName").value("光伏逆变器（批量测试）"));
        mvc.perform(get("/api/v1/batch-jobs?state=PAUSED").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].id").value(desiredJob));
        mvc.perform(get("/api/v1/batch-jobs?type=INVOKE_SERVICE&productKey=" + productKey).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].id").value(serviceJob));
        mvc.perform(get("/api/v1/batch-jobs?productKey=other").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/v1/batch-jobs?size=1&page=2").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.items[0].id").value(desiredJob));
        mvc.perform(get("/api/v1/batch-jobs?state=DONE").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isBadRequest());
    }

    @Test
    void viewerCanReadButNotWrite() throws Exception {
        long id = createdId(admin, desired(80));
        mvc.perform(get("/api/v1/batch-jobs").header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/api/v1/batch-jobs/{id}", id).header(HttpHeaders.AUTHORIZATION, viewer)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/batch-jobs/{id}/items", id).header(HttpHeaders.AUTHORIZATION, viewer)).andExpect(status().isOk());
        create(viewer, desired(80)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/batch-jobs/preview").header(HttpHeaders.AUTHORIZATION, viewer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"productKey\":\"%s\"}".formatted(productKey)))
                .andExpect(status().isForbidden());
        for (String action : List.of("pause", "resume", "cancel")) {
            control(viewer, id, action).andExpect(status().isForbidden());
        }
        assertThat(jdbc.queryForObject("select state from batch_job where id = ?", String.class, id)).isEqualTo("RUNNING");
    }

    @Test
    void otherTenantSees404() throws Exception {
        long id = createdId(admin, desired(80));
        long other = createTenant("bj-");
        String otherAdmin = bearer(login(createUser(other, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/batch-jobs/{id}", id).header(HttpHeaders.AUTHORIZATION, otherAdmin)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/batch-jobs/{id}/items", id).header(HttpHeaders.AUTHORIZATION, otherAdmin)).andExpect(status().isNotFound());
        control(otherAdmin, id, "cancel").andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/batch-jobs").header(HttpHeaders.AUTHORIZATION, otherAdmin)).andExpect(jsonPath("$.total").value(0));
        // 别的租户用这个产品创建：产品不存在 404
        create(otherAdmin, desired(80)).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select state from batch_job where id = ?", String.class, id)).isEqualTo("RUNNING");
    }

    @Test
    void impersonatedCreateRecordsPlatformAdmin() throws Exception {
        String body = mvc.perform(post("/api/v1/platform/tenants/{c}/enter", tenantCode(tenant))
                        .header(HttpHeaders.AUTHORIZATION, bearer(loginAsPlatformAdmin())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String token = bearer(JsonPath.read(body, "$.accessToken"));
        long id = ((Number) JsonPath.read(create(token, desired(80)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.impersonated").value(true))
                .andExpect(jsonPath("$.createdByName").value(PLATFORM_ADMIN))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id")).longValue();
        Map<String, Object> row = jdbc.queryForMap("select run_as_user_id, created_by, impersonated, tenant_id from batch_job where id = ?", id);
        assertThat(row.get("impersonated")).isEqualTo(true);
        assertThat(((Number) row.get("run_as_user_id")).longValue()).isEqualTo(userId(PLATFORM_ADMIN));
        assertThat(((Number) row.get("tenant_id")).longValue()).isEqualTo(tenant);
    }

    @Test
    void createFromFailedDevicesOfAnotherJob() throws Exception {
        long source = createdId(admin, desired(80));
        jdbc.update("update batch_job set state = 'COMPLETED', pending_count = 0, succeeded_count = 1, failed_count = 1, "
                + "unknown_count = 1 where id = ?", source);
        jdbc.update("update batch_job_item set state = case seq when 1 then 'SUCCEEDED' when 2 then 'FAILED' else 'UNKNOWN' end "
                + "where job_id = ?", source);
        create(admin, body("重试", "SET_DESIRED", "{\"fromJobId\":" + source + "}", "{\"desired\":{\"powerLimit\":80}}", null))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.counts.total").value(2))
                .andExpect(jsonPath("$.target.type").value("JOB"))
                .andExpect(jsonPath("$.target.fromJobId").value(source));
        create(admin, body("重试", "SET_DESIRED", "{\"fromJobId\":" + source + ",\"states\":[\"UNKNOWN\"]}",
                "{\"desired\":{\"powerLimit\":80}}", null))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.counts.total").value(1));
    }
}
