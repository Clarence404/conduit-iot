package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * API 密钥认证过滤器（V0.7-A spec 5.2、第 6 节，shadow 授权模式）：密钥等同所属用户、认证失败一律 401 且只在指标区分原因、
 * 开放清单外 403、只读密钥拒写、角色与改密码闸门照常生效、吊销 / 停用 / 改角色下一请求即生效、路径变形拿不到身份与密钥管理接口、
 * 固件下载与非 /api/v1 路径不被处理、JWT 不受影响、最后使用时间 60 秒节流。
 */
class ApiKeyAuthIT extends IntegrationTestBase {

    private static final List<String> REASONS = List.of("ok", "malformed", "not_found", "revoked", "expired",
            "user_disabled", "tenant_disabled", "bad_secret");

    @Autowired
    ObjectMapper json;

    @Autowired
    MeterRegistry meters;

    private long tenant;
    private String adminName;
    private String adminJwt;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("aka-");
        adminName = createUser(tenant, Roles.TENANT_ADMIN, false);
        adminJwt = bearer(login(adminName, TEST_PASSWORD));
    }

    /** 新建的密钥：库 id、keyId 与完整文本。 */
    private record Key(long id, String keyId, String token) {
        String header() {
            return "Bearer " + token;
        }
    }

    private Key createKey(String jwt, String access) throws Exception {
        String body = mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"%s\",\"access\":\"%s\"}".formatted(unique("k"), access)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode v = json.readTree(body);
        return new Key(v.path("key").path("id").asLong(), v.path("key").path("keyId").asText(), v.path("token").asText());
    }

    private ResultActions call(MockHttpServletRequestBuilder request, Key key) throws Exception {
        return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, key.header()));
    }

    private ResultActions callRaw(MockHttpServletRequestBuilder request, String authorization) throws Exception {
        return mvc.perform(request.header(HttpHeaders.AUTHORIZATION, authorization));
    }

    private String code(ResultActions r) throws Exception {
        String body = r.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return body.isEmpty() ? null : json.readTree(body).path("code").asText(null);
    }

    private double authCount(String result) {
        Counter c = meters.find("conduit.api.auth").tag("result", result).counter();
        return c == null ? 0 : c.count();
    }

    private Map<String, Double> authCounts() {
        Map<String, Double> m = new LinkedHashMap<>();
        REASONS.forEach(r -> m.put(r, authCount(r)));
        return m;
    }

    private ResultActions createProduct(Key key) throws Exception {
        return call(post("/api/v1/products").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"%s\"}".formatted(unique("密钥产品"))), key);
    }

    @Test
    void fullKeyActsAsUser() throws Exception {
        Key key = createKey(adminJwt, "FULL");
        call(get("/api/v1/devices"), key).andExpect(status().isOk());
        createProduct(key).andExpect(status().isCreated());
    }

    @Test
    void invalidVariants401() throws Exception {
        Key revoked = createKey(adminJwt, "FULL");
        mvc.perform(post("/api/v1/me/api-keys/{id}/revoke", revoked.id()).header(HttpHeaders.AUTHORIZATION, adminJwt))
                .andExpect(status().isOk());
        Key expired = createKey(adminJwt, "FULL");
        jdbc.update("update api_key set expires_at = now() - interval '1 day' where id = ?", expired.id());
        Key good = createKey(adminJwt, "FULL");

        String disabledUser = createUser(tenant, Roles.TENANT_ADMIN, false);
        Key userKey = createKey(bearer(login(disabledUser, TEST_PASSWORD)), "FULL");
        jdbc.update("update app_user set status = 'DISABLED' where username = ?", disabledUser);

        long otherTenant = createTenant("akb-");
        String otherAdmin = createUser(otherTenant, Roles.TENANT_ADMIN, false);
        Key tenantKey = createKey(bearer(login(otherAdmin, TEST_PASSWORD)), "FULL");
        jdbc.update("update tenant set status = 'DISABLED' where id = ?", otherTenant);

        String randomKeyId = ApiKeyTokens.generate(new SecureRandom()).keyId();
        String someSecret = ApiKeyTokens.generate(new SecureRandom()).secret();
        Map<String, String> variants = new LinkedHashMap<>();
        variants.put("malformed", "Bearer cdk_not-a-key");
        variants.put("not_found", "Bearer cdk_" + randomKeyId + "_" + someSecret);
        variants.put("bad_secret", "Bearer cdk_" + good.keyId() + "_" + someSecret);
        variants.put("revoked", revoked.header());
        variants.put("expired", expired.header());
        variants.put("user_disabled", userKey.header());
        variants.put("tenant_disabled", tenantKey.header());

        String firstBody = null;
        for (Map.Entry<String, String> v : variants.entrySet()) {
            Map<String, Double> before = authCounts();
            MockHttpServletResponse res = callRaw(get("/api/v1/devices"), v.getValue())
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("API_KEY_INVALID"))
                    .andReturn().getResponse();
            String body = res.getContentAsString(StandardCharsets.UTF_8);
            assertThat(body).as(v.getKey()).doesNotContain(v.getValue().substring(7));
            if (firstBody == null) {
                firstBody = body;
            } else {
                assertThat(body).as(v.getKey()).isEqualTo(firstBody);
            }
            Map<String, Double> after = authCounts();
            for (String reason : REASONS) {
                double expectedDelta = reason.equals(v.getKey()) ? 1 : 0;
                assertThat(after.get(reason) - before.get(reason)).as(v.getKey() + " -> " + reason)
                        .isEqualTo(expectedDelta);
            }
        }
        double okBefore = authCount("ok");
        call(get("/api/v1/devices"), good).andExpect(status().isOk());
        assertThat(authCount("ok") - okBefore).isEqualTo(1);
    }

    /** 无效密钥的 401 按 Accept-Language 本地化（国际化 A）。 */
    @Test
    void invalidKeyEnglish() throws Exception {
        String header = "Bearer cdk_" + ApiKeyTokens.generate(new SecureRandom()).keyId() + "_"
                + ApiKeyTokens.generate(new SecureRandom()).secret();
        mvc.perform(get("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, header)
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("API_KEY_INVALID"))
                .andExpect(jsonPath("$.detail").value("API key is invalid, revoked or expired"));
        mvc.perform(get("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, header))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("API 密钥无效、已吊销或已过期"));
    }

    @Test
    void closedPath403() throws Exception {
        Key key = createKey(adminJwt, "FULL");
        for (String path : List.of("/api/v1/users", "/api/v1/auth/me", "/api/v1/platform/overview", "/api/v1/roles",
                "/api/v1/invitations", "/api/v1/authorization/me")) {
            call(get(path), key).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("API_KEY_PATH_NOT_ALLOWED"));
        }
    }

    @Test
    void keyCannotManageKeys() throws Exception {
        Key key = createKey(adminJwt, "FULL");
        Key other = createKey(adminJwt, "FULL");
        long before = jdbc.queryForObject("select count(*) from api_key where tenant_id = ?", Long.class, tenant);

        call(post("/api/v1/me/api-keys").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"续命\",\"access\":\"FULL\"}"), key)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("API_KEY_PATH_NOT_ALLOWED"));
        call(get("/api/v1/me/api-keys"), key)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("API_KEY_PATH_NOT_ALLOWED"));
        call(post("/api/v1/api-keys/{id}/revoke", other.id()), key)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("API_KEY_PATH_NOT_ALLOWED"));
        call(post("/api/v1/me/api-keys/{id}/revoke", other.id()), key)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("API_KEY_PATH_NOT_ALLOWED"));
        call(get("/api/v1/api-keys"), key)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("API_KEY_PATH_NOT_ALLOWED"));

        assertThat(jdbc.queryForObject("select count(*) from api_key where tenant_id = ?", Long.class, tenant))
                .isEqualTo(before);
        assertThat(jdbc.queryForObject("select status from api_key where id = ?", String.class, other.id()))
                .isEqualTo("ACTIVE");
    }

    @Test
    void pathTricksNeverReachClosedEndpoints() throws Exception {
        Key key = createKey(adminJwt, "FULL");
        Key other = createKey(adminJwt, "FULL");
        long before = jdbc.queryForObject("select count(*) from api_key where tenant_id = ?", Long.class, tenant);
        // 防火墙（StrictHttpFirewall）在过滤链之前以 400 拒绝的变形；断言只放宽到 400 / 403，绝不 200
        List<String> paths = List.of(
                "/api/v1/devices/%2e%2e/users",
                "/api/v1/devices/%2E%2E/api-keys",
                "/api/v1/devices/../me/api-keys",
                "/api/v1/devices/./../users",
                "/api/v1/devices/..%2f..%2fusers",
                "/api/v1/devices%2f..%2fusers",
                "/api/v1/devices;x=1/../users",
                "/api/v1/devices/%252e%252e/users",
                "/api/v1//users",
                "/api/v1/devices\\..\\users");
        for (String path : paths) {
            for (MockHttpServletRequestBuilder request : List.of(get(URI.create(path.replace("\\", "%5C"))),
                    post(URI.create(path.replace("\\", "%5C"))).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"绕过\",\"access\":\"FULL\"}"))) {
                int status = call(request, key).andReturn().getResponse().getStatus();
                assertThat(status).as(path).isIn(400, 403);
            }
        }
        // 防火墙放行的路径由开放清单拒绝：恰好 403 API_KEY_PATH_NOT_ALLOWED
        for (String path : List.of("/api/v1/projects/p1/members", "/api/v1/projects/p1/members/",
                "/api/v1/projects/p1/members/u1", "/api/v1/devicesX")) {
            call(get(URI.create(path)), key).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("API_KEY_PATH_NOT_ALLOWED"));
            call(post(URI.create(path)).contentType(MediaType.APPLICATION_JSON).content("{}"), key)
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("API_KEY_PATH_NOT_ALLOWED"));
        }
        call(post(URI.create("/api/v1/devices/../api-keys/" + other.id() + "/revoke")), key)
                .andExpect(result -> assertThat(result.getResponse().getStatus()).isIn(400, 403));
        assertThat(jdbc.queryForObject("select count(*) from api_key where tenant_id = ?", Long.class, tenant))
                .isEqualTo(before);
        assertThat(jdbc.queryForObject("select status from api_key where id = ?", String.class, other.id()))
                .isEqualTo("ACTIVE");
    }

    @Test
    void readOnlyKey() throws Exception {
        Key key = createKey(adminJwt, "READ_ONLY");
        call(get("/api/v1/devices"), key).andExpect(status().isOk());
        createProduct(key).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("API_KEY_READ_ONLY"));
        call(post("/api/v1/telemetry/latest/batch").contentType(MediaType.APPLICATION_JSON)
                .content("{\"items\":[{\"deviceKey\":\"nope\",\"properties\":[\"pac\"]}]}"), key)
                .andExpect(status().isOk());
        ResultActions preview = call(post("/api/v1/batch-jobs/preview").contentType(MediaType.APPLICATION_JSON)
                .content("{\"productKey\":\"nope\",\"target\":{}}"), key);
        assertThat(code(preview)).isNotEqualTo("API_KEY_READ_ONLY");
        assertThat(preview.andReturn().getResponse().getStatus()).isNotEqualTo(401);
        MockMultipartFile file = new MockMultipartFile("file", "d.csv", "text/csv",
                "name\n设备\n".getBytes(StandardCharsets.UTF_8));
        call(multipart("/api/v1/device-imports").file(file).param("productKey", "nope").param("dryRun", "true"), key)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("API_KEY_READ_ONLY"));
        call(get("/api/v1/alarms/{id}/assignees", 1), key)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("API_KEY_READ_ONLY"));
        call(get("/api/v1/report-schedules/recipients"), key)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("API_KEY_READ_ONLY"));
    }

    @Test
    void viewerFullKeyStillLimitedByRole() throws Exception {
        String viewer = createUser(tenant, Roles.TENANT_VIEWER, false);
        Key key = createKey(bearer(login(viewer, TEST_PASSWORD)), "FULL");
        call(get("/api/v1/devices"), key).andExpect(status().isOk());
        ResultActions r = createProduct(key).andExpect(status().isForbidden());
        assertThat(code(r)).isNotEqualTo("API_KEY_READ_ONLY");
    }

    @Test
    void mustChangePasswordBlocks() throws Exception {
        Key key = createKey(adminJwt, "FULL");
        jdbc.update("update app_user set must_change_password = true where username = ?", adminName);
        call(get("/api/v1/devices"), key).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PASSWORD_CHANGE_REQUIRED"));
    }

    @Test
    void revocationEffectiveNextRequest() throws Exception {
        Key revoked = createKey(adminJwt, "FULL");
        call(get("/api/v1/devices"), revoked).andExpect(status().isOk());
        mvc.perform(post("/api/v1/me/api-keys/{id}/revoke", revoked.id()).header(HttpHeaders.AUTHORIZATION, adminJwt))
                .andExpect(status().isOk());
        call(get("/api/v1/devices"), revoked).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("API_KEY_INVALID"));

        String u1 = createUser(tenant, Roles.TENANT_ADMIN, false);
        Key userKey = createKey(bearer(login(u1, TEST_PASSWORD)), "FULL");
        call(get("/api/v1/devices"), userKey).andExpect(status().isOk());
        jdbc.update("update app_user set status = 'DISABLED' where username = ?", u1);
        call(get("/api/v1/devices"), userKey).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("API_KEY_INVALID"));

        long t2 = createTenant("akc-");
        Key tenantKey = createKey(bearer(login(createUser(t2, Roles.TENANT_ADMIN, false), TEST_PASSWORD)), "FULL");
        call(get("/api/v1/devices"), tenantKey).andExpect(status().isOk());
        jdbc.update("update tenant set status = 'DISABLED' where id = ?", t2);
        call(get("/api/v1/devices"), tenantKey).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("API_KEY_INVALID"));

        String u2 = createUser(tenant, Roles.TENANT_ADMIN, false);
        Key roleKey = createKey(bearer(login(u2, TEST_PASSWORD)), "FULL");
        createProduct(roleKey).andExpect(status().isCreated());
        jdbc.update("update app_user set role = ? where username = ?", Roles.TENANT_VIEWER, u2);
        ResultActions r = createProduct(roleKey).andExpect(status().isForbidden());
        assertThat(code(r)).isNotEqualTo("API_KEY_READ_ONLY");
        call(get("/api/v1/devices"), roleKey).andExpect(status().isOk());
    }

    @Test
    void otaDownloadWithCdkLikeTokenUntouched() throws Exception {
        Key key = createKey(adminJwt, "FULL");
        String fakeKeyId = ApiKeyTokens.generate(new SecureRandom()).keyId();
        String lookalike = "Bearer cdk_" + fakeKeyId + "_" + ApiKeyTokens.generate(new SecureRandom()).secret();
        Map<String, Double> before = authCounts();
        callRaw(get("/api/v1/ota/download/u-01ARZ3NDEKTSV4RRFFQ69G5FAV"), lookalike).andExpect(status().isNotFound());
        call(get("/api/v1/ota/download/u-01ARZ3NDEKTSV4RRFFQ69G5FAV"), key).andExpect(status().isNotFound());
        assertThat(authCounts()).isEqualTo(before);
    }

    @Test
    void nonApiPathsIgnored() throws Exception {
        Key key = createKey(adminJwt, "FULL");
        Map<String, Double> before = authCounts();
        call(get("/actuator/prometheus"), key).andExpect(status().isUnauthorized());
        int plain = mvc.perform(get("/internal/metrics")).andReturn().getResponse().getStatus();
        int withKey = call(get("/internal/metrics"), key).andReturn().getResponse().getStatus();
        assertThat(withKey).isEqualTo(plain);
        assertThat(authCounts()).isEqualTo(before);
    }

    @Test
    void jwtUnaffected() throws Exception {
        mvc.perform(get("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, adminJwt)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/auth/me").header(HttpHeaders.AUTHORIZATION, adminJwt)).andExpect(status().isOk());
        String jwt = adminJwt.substring(7);
        String fake = "Bearer cdk_" + ApiKeyTokens.generate(new SecureRandom()).keyId() + "_"
                + ApiKeyTokens.generate(new SecureRandom()).secret();
        mvc.perform(get("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, fake)
                        .cookie(new Cookie("conduit_refresh", jwt), new Cookie("access_token", jwt)))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("API_KEY_INVALID"));
        // 非 /api/v1 路径上 cdk_ 值既不当密钥也不当 JWT：按未认证处理
        mvc.perform(get("/actuator/info").header(HttpHeaders.AUTHORIZATION, "Bearer cdk_" + jwt))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void lastUsedThrottled() throws Exception {
        Key key = createKey(adminJwt, "FULL");
        assertThat(jdbc.queryForObject("select last_used_at from api_key where id = ?", Timestamp.class, key.id())).isNull();
        call(get("/api/v1/devices"), key).andExpect(status().isOk());
        Timestamp first = jdbc.queryForObject("select last_used_at from api_key where id = ?", Timestamp.class, key.id());
        assertThat(first).isNotNull();
        assertThat(jdbc.queryForObject("select last_used_ip from api_key where id = ?", String.class, key.id())).isNotBlank();

        call(get("/api/v1/devices"), key).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select last_used_at from api_key where id = ?", Timestamp.class, key.id()))
                .isEqualTo(first);

        jdbc.update("update api_key set last_used_at = last_used_at - interval '61 seconds' where id = ?", key.id());
        Timestamp rewound = jdbc.queryForObject("select last_used_at from api_key where id = ?", Timestamp.class, key.id());
        call(get("/api/v1/devices"), key).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select last_used_at from api_key where id = ?", Timestamp.class, key.id()))
                .isAfter(rewound);
    }

    @Test
    void principalHasNoSession() throws Exception {
        Key key = createKey(adminJwt, "FULL");
        call(get("/api/v1/overview"), key).andExpect(status().isOk());
        // 密钥身份没有服务端会话：吊销该用户全部会话不影响密钥
        jdbc.update("update user_session set revoked_at = now() where user_id = ?", userId(adminName));
        call(get("/api/v1/overview"), key).andExpect(status().isOk());
        mvc.perform(get("/api/v1/overview").header(HttpHeaders.AUTHORIZATION, adminJwt)).andExpect(status().isUnauthorized());
    }
}
