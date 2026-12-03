package dev.conduit.server.batch;

import dev.conduit.server.auth.Roles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的执行身份（V0.4-A3 spec 7）：执行器以执行身份解析授权范围、设置 {@code AuthorizationContext(scope, device.command)}
 * 后调用 A1 / A2。执行身份对某台设备已无 device.command → 该设备 SKIPPED(PERMISSION_REVOKED)，其余照常；
 * 在任务范围上已无 batch.manage → 任务 PAUSED(PERMISSION)。
 * <p>执行身份是项目管理员（只绑定项目甲），任务圈选项目甲。{@code @DirtiesContext}：上下文带着运行中的执行器。
 */
@SpringBootTest(properties = {
        "conduit.authorization.mode=enforce",
        "conduit.batch.executor.enabled=true",
        "conduit.batch.poll=200ms",
        "conduit.batch.tick=200ms",
        "conduit.batch.heartbeat=1s",
        "conduit.batch.lease=5s"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class BatchJobExecutionEnforceIT extends BatchExecutionSupport {

    private String memberName;
    private String member;
    private long otherSite;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenant();
        // 与 BatchJobApiEnforceIT 相同：先以租户管理员访问一次角色接口
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/roles")
                .header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        long otherProject = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '项目乙') returning id",
                Long.class, tenant, unique("p"));
        otherSite = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '乙一站') returning id",
                Long.class, tenant, otherProject, unique("s"));
        memberName = createUser(tenant, Roles.TENANT_VIEWER, false);
        bind("PROJECT_ADMIN");
        member = bearer(login(memberName, TEST_PASSWORD));
    }

    /** 把成员的绑定整体替换为项目甲上的给定角色。 */
    private void bind(String role) throws Exception {
        mvc.perform(put("/api/v1/users/{u}/bindings", memberName).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"%s\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]".formatted(role, projectCode)))
                .andExpect(status().isOk());
    }

    private long projectJob(String extra) throws Exception {
        String body = """
                {"name":"项目甲限值","type":"SET_DESIRED","productKey":"%s","target":{"projectId":%d},
                 "payload":{"desired":{"powerLimit":80}}%s}
                """.formatted(productKey, project, extra == null ? "" : "," + extra);
        String response = mvc.perform(post("/api/v1/batch-jobs").header(HttpHeaders.AUTHORIZATION, member)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return ((Number) com.jayway.jsonpath.JsonPath.read(response, "$.id")).longValue();
    }

    @Test
    void enforceRevokedDeviceSkipped() throws Exception {
        List<String> keys = devices(3, "d", true);
        long id = projectJob("\"rate\":1");
        control(member, id, "pause");
        // 暂停期间把最后一台移到项目乙：执行身份（项目甲管理员）对它已无 device.command
        jdbc.update("update device set site_id = ? where device_key = ?", otherSite, keys.get(2));
        control(member, id, "resume");

        waitUntil("job completed", () -> "COMPLETED".equals(state(id)) && count(id, "running_count") == 0);
        Map<String, Object> revoked = item(id, keys.get(2));
        assertThat(revoked.get("state")).isEqualTo("SKIPPED");
        assertThat(revoked.get("reason")).isEqualTo("PERMISSION_REVOKED");
        assertThat(jdbc.queryForObject("select count(*) from device_shadow where device_id = ?", Integer.class,
                deviceId(keys.get(2)))).isZero();
        assertThat(count(id, "succeeded_count")).isEqualTo(2);
        assertCountsConsistent(id);
    }

    @Test
    void lostBatchManagePausesWithPermission() throws Exception {
        devices(3, "d", true);
        long id = projectJob("\"rate\":1");
        bind("VIEWER");

        waitUntil("permission pause", () -> "PAUSED".equals(state(id)));
        assertThat(job(id).get("pause_reason")).isEqualTo("PERMISSION");
        int started = count(id, "succeeded_count") + count(id, "running_count");
        Thread.sleep(1200);
        assertThat(count(id, "succeeded_count") + count(id, "running_count")).isEqualTo(started);
        assertThat(count(id, "pending_count")).isPositive();
        assertCountsConsistent(id);
    }
}
