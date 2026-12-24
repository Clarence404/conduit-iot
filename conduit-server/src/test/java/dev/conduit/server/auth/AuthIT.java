package dev.conduit.server.auth;

import dev.conduit.server.support.IntegrationTestBase;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.emptyString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 认证接口集成测试：登录、刷新、登出、/me，以及当前用户视图中的租户名称。 */
class AuthIT extends IntegrationTestBase {

    private MvcResult login(String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"" + password + "\"}"))
                .andReturn();
    }

    @Test
    void loginReturnsAccessTokenAndRefreshCookie() throws Exception {
        MvcResult result = login("admin-pass-123");

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        String setCookie = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).contains("conduit_refresh=").contains("HttpOnly")
                .contains("SameSite=Strict").contains("Path=/api/v1/auth");
        assertThat(result.getResponse().getContentAsString()).contains("\"tenantName\":\"默认租户\"");
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, bearer(loginAsAdmin())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("admin"))
                .andExpect(jsonPath("$.role").value("TENANT_ADMIN"))
                .andExpect(jsonPath("$.tenantName").value("默认租户"));
    }

    @Test
    void wrongPasswordIsUnauthorizedProblem() throws Exception {
        MvcResult result = login("nope");

        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(result.getResponse().getContentType()).startsWith("application/problem+json");
    }

    /** 登录请求体校验：内建约束文字来自目录，英文请求得到英文、不随 JVM 缺省语言；响应为带 charset 的 problem+json。 */
    @Test
    void blankLoginFieldLocalized() throws Exception {
        mvc.perform(post("/api/v1/auth/login").header(HttpHeaders.ACCEPT_LANGUAGE, "en")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"\",\"password\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType("application/problem+json;charset=UTF-8"))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("username"))
                .andExpect(jsonPath("$.detail").value("username: must not be blank"));
        mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"username\":\"admin\",\"password\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.path").value("password"))
                .andExpect(jsonPath("$.detail").value("password：不能为空"));
    }

    @Test
    void protectedEndpointRequiresToken() throws Exception {
        mvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer garbage"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void refreshIssuesNewAccessTokenFromCookie() throws Exception {
        MvcResult loginResult = login("admin-pass-123");
        Cookie refresh = loginResult.getResponse().getCookie("conduit_refresh");

        mvc.perform(post("/api/v1/auth/refresh").cookie(refresh))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken", not(emptyString())));
    }

    @Test
    void refreshWithoutCookieIsUnauthorized() throws Exception {
        mvc.perform(post("/api/v1/auth/refresh")).andExpect(status().isUnauthorized());
    }

    @Test
    void refreshRejectsAccessTokenInCookie() throws Exception {
        mvc.perform(post("/api/v1/auth/refresh").cookie(new Cookie("conduit_refresh", loginAsAdmin())))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void logoutClearsCookie() throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/auth/logout")).andExpect(status().isNoContent()).andReturn();

        assertThat(result.getResponse().getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0");
    }

    /** 过滤器层 401 按 Accept-Language 本地化（国际化 A）；不带头仍为中文。 */
    @Test
    void unauthenticatedEnglish() throws Exception {
        mvc.perform(get("/api/v1/devices").header(HttpHeaders.ACCEPT_LANGUAGE, "en"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.detail").value("Not authenticated or session expired"));
        mvc.perform(get("/api/v1/devices"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.detail").value("未认证或登录已过期"));
    }

    /** 只读用户的写请求被路径矩阵拒绝：403 FORBIDDEN，英文 detail。 */
    @Test
    void forbiddenEnglish() throws Exception {
        String viewer = createUser(defaultTenantId(), Roles.TENANT_VIEWER, false);
        String token = login(viewer, TEST_PASSWORD);
        mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en-US,en;q=0.9")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(jsonPath("$.detail").value("Permission denied"));
        mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("无权限"));
    }

    /** 需改密码的闸门：403 PASSWORD_CHANGE_REQUIRED，英文与中文 detail。 */
    @Test
    void passwordChangeEnglish() throws Exception {
        String username = createUser(createTenant("auth-"), Roles.TENANT_ADMIN, true);
        String token = login(username, TEST_PASSWORD);
        mvc.perform(get("/api/v1/products").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PASSWORD_CHANGE_REQUIRED"))
                .andExpect(jsonPath("$.detail").value("Please change your password first"));
        mvc.perform(get("/api/v1/products").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("请先修改密码"));
    }
}
