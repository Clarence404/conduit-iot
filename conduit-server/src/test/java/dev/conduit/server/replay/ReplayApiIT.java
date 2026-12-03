package dev.conduit.server.replay;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 遥测重放接口集成测试：参数校验（400）、没有运行中任务时取消返回 409、状态查询可用，
 * 以及只有未代入的平台管理员能访问这三个接口。
 * 本类把执行者的认领轮询间隔设为 1 小时（因此拥有独立的 Spring 上下文与容器），提交的任务不会被自动认领，
 * 「任务正在运行」的状态可以确定地构造；需要时由测试直接调用 {@link ReplayRunner#pollOnce()} 放行。
 * 不要把它「整理」进共享上下文，否则会破坏这个测试缝。
 */
@TestPropertySource(properties = "conduit.replay.poll=1h")
class ReplayApiIT extends IntegrationTestBase {

    private static final String PATH = "/api/v1/platform/telemetry/replay";

    private String sys;

    @Autowired
    ReplayRunner runner;

    @BeforeEach
    void setUp() throws Exception {
        sys = loginAsPlatformAdmin();
    }

    /** 以平台管理员提交一次重放，返回响应以便断言状态码与响应体。 */
    private ResultActions submit(String body) throws Exception {
        return mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, bearer(sys))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 某身份访问某方法时的状态码，用来断言权限矩阵。 */
    private int statusOf(String token, HttpMethod method) throws Exception {
        MockHttpServletRequestBuilder builder = request(method, PATH)
                .header(HttpHeaders.AUTHORIZATION, bearer(token));
        if (method == HttpMethod.POST) {
            builder.contentType(MediaType.APPLICATION_JSON).content("{\"from\":0,\"to\":1000}");
        }
        return mvc.perform(builder).andReturn().getResponse().getStatus();
    }

    @Test
    void rejectsAnInvertedOrEmptyRange() throws Exception {
        submit("{\"from\":1760400000000,\"to\":1760400000000}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("from 必须小于 to"));
        submit("{\"from\":1760400001000,\"to\":1760400000000}").andExpect(status().isBadRequest());
    }

    @Test
    void rejectsMissingBoundsAndAnEmptyBody() throws Exception {
        submit("{\"from\":1760400000000}").andExpect(status().isBadRequest());
        submit("{}").andExpect(status().isBadRequest());
        mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, bearer(sys))
                .contentType(MediaType.APPLICATION_JSON)).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsBoundsOutsideTheAllowedRange() throws Exception {
        submit("{\"from\":-1,\"to\":1000}").andExpect(status().isBadRequest());
        submit("{\"from\":0,\"to\":253402300800000}").andExpect(status().isBadRequest());
    }

    @Test
    void rejectsASpanLongerThanSixHours() throws Exception {
        submit("{\"from\":0,\"to\":21600001}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("时间跨度不能超过 6 小时"));
    }

    @Test
    void cancellingWithoutARunningTaskIsAConflict() throws Exception {
        mvc.perform(delete(PATH).header(HttpHeaders.AUTHORIZATION, bearer(sys)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("没有正在运行的重放任务"));
    }

    @Test
    void submittingWhileATaskIsRunningIsAConflictAndCancelStopsIt() throws Exception {
        // 执行者不会自动认领，所以第一次提交后任务一直是 RUNNING，第二次提交走真实的 409 路径。
        try {
            submit("{\"from\":0,\"to\":1000}").andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("RUNNING"));
            submit("{\"from\":0,\"to\":1000}").andExpect(status().isConflict())
                    .andExpect(jsonPath("$.detail").value("已有重放任务正在运行"));
            mvc.perform(delete(PATH).header(HttpHeaders.AUTHORIZATION, bearer(sys)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("RUNNING"));
        } finally {
            // 放行任务：执行者认领后发现已请求取消，直接置为 CANCELLED，不影响其他测试看到的「没有运行中任务」。
            runner.pollOnce();
        }
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, bearer(sys)))
                .andExpect(jsonPath("$.state").value("CANCELLED"));
    }

    @Test
    void anImpersonatingPlatformAdminCannotReachAnyOfTheThreeEndpoints() throws Exception {
        String code = tenantCode(createTenant("rp-"));
        String body = mvc.perform(post("/api/v1/platform/tenants/{c}/enter", code)
                        .header(HttpHeaders.AUTHORIZATION, bearer(sys)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String impersonation = JsonPath.read(body, "$.accessToken");

        assertThat(statusOf(impersonation, HttpMethod.GET)).isEqualTo(403);
        assertThat(statusOf(impersonation, HttpMethod.POST)).isEqualTo(403);
        assertThat(statusOf(impersonation, HttpMethod.DELETE)).isEqualTo(403);
    }

    @Test
    void theStatusEndpointAnswersThePlatformAdmin() throws Exception {
        mvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, bearer(sys)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").exists());
    }

    @Test
    void tenantRolesCannotReachAnyOfTheThreeEndpoints() throws Exception {
        long tenantId = createTenant("rp-");
        String admin = login(createUser(tenantId, Roles.TENANT_ADMIN, false), TEST_PASSWORD);
        String viewer = login(createUser(tenantId, Roles.TENANT_VIEWER, false), TEST_PASSWORD);

        for (String token : new String[]{admin, viewer}) {
            assertThat(statusOf(token, HttpMethod.GET)).isEqualTo(403);
            assertThat(statusOf(token, HttpMethod.POST)).isEqualTo(403);
            assertThat(statusOf(token, HttpMethod.DELETE)).isEqualTo(403);
        }
    }
}
