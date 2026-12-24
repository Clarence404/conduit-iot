package dev.conduit.server.auth;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import jakarta.servlet.http.Cookie;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 个人接口集成测试：修改显示名称；需改密码时只放行 /auth/me、修改密码与登出，其余 403 PASSWORD_CHANGE_REQUIRED；
 * 修改密码成功后换发令牌并解除限制；原密码错误、新密码不合规或与原密码相同 400；代入期间修改密码 409；
 * 仍需改密码时续期（带 access token 或不带）都成功，且新令牌仍带 mcp。
 */
class MeApiIT extends IntegrationTestBase {

    private static final String NEW_PASSWORD = "Changed-pass-456";

    @Autowired
    JwtService jwt;

    private ResultActions changePassword(String token, String oldPassword, String newPassword) throws Exception {
        return mvc.perform(put("/api/v1/me/password").header(HttpHeaders.AUTHORIZATION, bearer(token))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"oldPassword\":\"%s\",\"newPassword\":\"%s\"}".formatted(oldPassword, newPassword)));
    }

    @Test
    void updatesAndClearsTheDisplayName() throws Exception {
        String token = login(createUser(createTenant("me-"), Roles.TENANT_VIEWER, false), TEST_PASSWORD);

        mvc.perform(put("/api/v1/me").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"  华东运维 张工  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("华东运维 张工"));
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(jsonPath("$.displayName").value("华东运维 张工"));
        mvc.perform(put("/api/v1/me").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"   \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").isEmpty());
    }

    @Test
    void mustChangePasswordGatesEverythingButTheAllowedEndpoints() throws Exception {
        String username = createUser(createTenant("me-"), Roles.TENANT_ADMIN, true);
        String token = login(username, TEST_PASSWORD);

        mvc.perform(get("/api/v1/products").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PASSWORD_CHANGE_REQUIRED"));
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mustChangePassword").value(true));
        mvc.perform(post("/api/v1/auth/logout").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isNoContent());

        // 登出会吊销该会话；改密码前先取得新的会话。
        String replacement = login(username, TEST_PASSWORD);

        String body = changePassword(replacement, TEST_PASSWORD, NEW_PASSWORD)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.mustChangePassword").value(false))
                .andReturn().getResponse().getContentAsString();
        String fresh = JsonPath.read(body, "$.accessToken");

        mvc.perform(get("/api/v1/products").header(HttpHeaders.AUTHORIZATION, bearer(fresh)))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select must_change_password from app_user where username = ?",
                Boolean.class, username)).isFalse();
        login(username, NEW_PASSWORD);
    }

    @Test
    void rejectsWrongWeakAndUnchangedPasswords() throws Exception {
        String token = login(createUser(createTenant("me-"), Roles.TENANT_VIEWER, false), TEST_PASSWORD);

        changePassword(token, "Wrong-pass-1", NEW_PASSWORD).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("原密码错误"));
        changePassword(token, TEST_PASSWORD, "short1").andExpect(status().isBadRequest());
        changePassword(token, TEST_PASSWORD, TEST_PASSWORD).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("新密码不能与原密码相同"));
    }

    @Test
    void impersonationCannotChangeThePassword() throws Exception {
        long tenant = createTenant("me-");
        long adminId = userId(PLATFORM_ADMIN);
        String token = jwt.issue(new AuthPrincipal(adminId, tenant, PLATFORM_ADMIN, Roles.TENANT_ADMIN, adminId, false),
                JwtService.TokenType.ACCESS);

        changePassword(token, PLATFORM_ADMIN_PASSWORD, NEW_PASSWORD).andExpect(status().isConflict());
    }

    @Test
    void refreshKeepsThePasswordChangeFlagWithAndWithoutAnAccessToken() throws Exception {
        String username = createUser(createTenant("me-"), Roles.TENANT_ADMIN, true);
        var login = loginResult(username, TEST_PASSWORD);
        String access = JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken");
        Cookie refresh = login.getResponse().getCookie(SessionService.REFRESH_COOKIE);

        // 带 access token（refresh 是公开接口，不要求登录）
        var refreshed = mvc.perform(post("/api/v1/auth/refresh").cookie(refresh)
                        .header(HttpHeaders.AUTHORIZATION, bearer(access)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.mustChangePassword").value(true))
                .andReturn().getResponse();
        String withAccess = refreshed.getContentAsString();
        // 不带 access token（access 已过期时与没有令牌等价）
        mvc.perform(post("/api/v1/auth/refresh").cookie(refresh)
                .header(HttpHeaders.AUTHORIZATION, bearer(access)))
                .andExpect(status().isUnauthorized());
        // 旧 cookie 只能用一次，这里改用续期成功时返回的新 cookie。
        String withoutAccess = mvc.perform(post("/api/v1/auth/refresh")
                        .cookie(refreshed.getCookie(SessionService.REFRESH_COOKIE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.mustChangePassword").value(true))
                .andReturn().getResponse().getContentAsString();

        for (String body : new String[]{withAccess, withoutAccess}) {
            String fresh = JsonPath.read(body, "$.accessToken");
            assertThat(jwt.parse(fresh, JwtService.TokenType.ACCESS).mustChangePassword()).isTrue();
        }
    }

    @Test
    void updateEmailAndOptOut() throws Exception {
        String username = createUser(createTenant("me-"), Roles.TENANT_VIEWER, false);
        String token = login(username, TEST_PASSWORD);
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(jsonPath("$.email").isEmpty())
                .andExpect(jsonPath("$.alarmEmailEnabled").value(true));

        mvc.perform(put("/api/v1/me").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayName\":\"张工\",\"email\":\"  Zhang.Gong@Example.test \",\"alarmEmailEnabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("Zhang.Gong@Example.test"))
                .andExpect(jsonPath("$.alarmEmailEnabled").value(false));
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(jsonPath("$.email").value("Zhang.Gong@Example.test"))
                .andExpect(jsonPath("$.alarmEmailEnabled").value(false));

        // 不带 email / alarmEmailEnabled 字段时保持原值（旧界面只提交显示名称）
        mvc.perform(put("/api/v1/me").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"张工\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("Zhang.Gong@Example.test"))
                .andExpect(jsonPath("$.alarmEmailEnabled").value(false));

        // email 为 null 清除；开关重新打开
        mvc.perform(put("/api/v1/me").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayName\":\"张工\",\"email\":null,\"alarmEmailEnabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").isEmpty())
                .andExpect(jsonPath("$.alarmEmailEnabled").value(true));
        assertThat(jdbc.queryForMap("select email, alarm_email_enabled from app_user where username = ?", username))
                .containsEntry("email", null).containsEntry("alarm_email_enabled", true);
    }

    @Test
    void absentDisplayNameIsKept() throws Exception {
        String token = login(createUser(createTenant("me-"), Roles.TENANT_VIEWER, false), TEST_PASSWORD);
        mvc.perform(put("/api/v1/me").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"王工\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.displayName").value("王工"));
        mvc.perform(put("/api/v1/me").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"alarmEmailEnabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("王工"))
                .andExpect(jsonPath("$.alarmEmailEnabled").value(false));
        mvc.perform(put("/api/v1/me").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":null}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.displayName").isEmpty());
    }

    @Test
    void localeRoundTrip() throws Exception {
        String username = createUser(createTenant("me-"), Roles.TENANT_VIEWER, false);
        String token = login(username, TEST_PASSWORD);
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(jsonPath("$.locale").isEmpty());

        putMe(token, "{\"locale\":\"en\"}").andExpect(status().isOk()).andExpect(jsonPath("$.locale").value("en"));
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(jsonPath("$.locale").value("en"));
        // 不带 locale 字段时保持原值
        putMe(token, "{\"displayName\":\"张工\"}").andExpect(jsonPath("$.locale").value("en"));
        putMe(token, "{\"locale\":\"zh-CN\"}").andExpect(jsonPath("$.locale").value("zh-CN"));
        putMe(token, "{\"locale\":null}").andExpect(status().isOk()).andExpect(jsonPath("$.locale").isEmpty());

        for (String bad : new String[]{"\"fr\"", "\"\""}) {
            putMe(token, "{\"locale\":" + bad + "}").andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                    .andExpect(jsonPath("$.path").value("locale"))
                    .andExpect(jsonPath("$.detail").value("语言只能是 zh-CN 或 en"));
        }
        mvc.perform(put("/api/v1/me").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"locale\":\"fr\"}"))
                .andExpect(jsonPath("$.detail").value("locale must be zh-CN or en"));
    }

    private ResultActions putMe(String token, String body) throws Exception {
        return mvc.perform(put("/api/v1/me").header(HttpHeaders.AUTHORIZATION, bearer(token))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void loginReturnsLocale() throws Exception {
        String username = createUser(createTenant("me-"), Roles.TENANT_VIEWER, false);
        jdbc.update("update app_user set locale = 'en' where username = ?", username);

        String body = loginResult(username, TEST_PASSWORD).getResponse().getContentAsString();

        assertThat((String) JsonPath.read(body, "$.user.locale")).isEqualTo("en");
    }

    @Test
    void dbCheckRejectsOther() throws Exception {
        String username = createUser(createTenant("me-"), Roles.TENANT_VIEWER, false);
        assertThatThrownBy(() -> jdbc.update("update app_user set locale = 'fr' where username = ?", username))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_app_user_locale");
    }

    @Test
    void invalidEmail400() throws Exception {
        String username = createUser(createTenant("me-"), Roles.TENANT_VIEWER, false);
        String token = login(username, TEST_PASSWORD);
        for (String bad : new String[]{"not-an-email", "a@b", "a b@example.test", "x".repeat(250) + "@example.test"}) {
            mvc.perform(put("/api/v1/me").header(HttpHeaders.AUTHORIZATION, bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"%s\"}".formatted(bad)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_EMAIL"));
        }
        assertThat(jdbc.queryForObject("select email from app_user where username = ?", String.class, username)).isNull();
    }
}
