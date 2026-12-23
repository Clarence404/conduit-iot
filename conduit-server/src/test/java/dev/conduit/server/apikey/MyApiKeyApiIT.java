package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 自己的 API 密钥接口 /api/v1/me/api-keys（shadow 授权模式，V0.7-A spec 9.1）：创建只返回一次完整文本、缺省值、
 * 字段校验与严格读取、重名与上限、吊销、只读用户可创建、平台管理员与代入身份 403、并发创建不超过上限。
 */
class MyApiKeyApiIT extends IntegrationTestBase {

    @Autowired
    ObjectMapper json;

    private long tenant;
    private String userName;
    private String user;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("ak-");
        userName = createUser(tenant, Roles.TENANT_ADMIN, false);
        user = bearer(login(userName, TEST_PASSWORD));
    }

    private ObjectNode body(String name) {
        ObjectNode b = json.createObjectNode();
        b.put("name", name);
        b.put("access", "FULL");
        return b;
    }

    private ResultActions create(String token, JsonNode body) throws Exception {
        return mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body.toString()));
    }

    private ResultActions list(String token) throws Exception {
        return mvc.perform(get("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, token));
    }

    private ResultActions revoke(String token, long id) throws Exception {
        return mvc.perform(post("/api/v1/me/api-keys/{id}/revoke", id).header(HttpHeaders.AUTHORIZATION, token));
    }

    private JsonNode tree(ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private long createOk(String token, String name) throws Exception {
        return tree(create(token, body(name)).andExpect(status().isCreated())).path("key").path("id").asLong();
    }

    private void expectError(ResultActions r, int status, String code) throws Exception {
        r.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code));
    }

    private void expectInvalid(ObjectNode b, String path) throws Exception {
        create(user, b).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value(path));
    }

    /** 直接写库插入一把密钥（不经接口），返回 id。 */
    private long insertKey(long tenantId, long userId, String name, String status, Instant expiresAt) {
        String keyId = ApiKeyTokens.generate(new java.security.SecureRandom()).keyId();
        return jdbc.queryForObject("""
                insert into api_key (tenant_id, user_id, key_id, secret_hash, name, access, rate_limit, status,
                    expires_at, created_by_name, revoked_at, revoked_by_name)
                values (?, ?, ?, ?, ?, 'FULL', 20, ?, ?, 'seed', ?, ?) returning id
                """, Long.class, tenantId, userId, keyId, "0".repeat(64), name, status,
                expiresAt == null ? null : java.sql.Timestamp.from(expiresAt),
                "REVOKED".equals(status) ? java.sql.Timestamp.from(Instant.now()) : null,
                "REVOKED".equals(status) ? "seed" : null);
    }

    @Test
    void createReturnsTokenOnce() throws Exception {
        JsonNode v = tree(create(user, body("集成脚本")).andExpect(status().isCreated()));
        JsonNode key = v.path("key");
        String keyId = key.path("keyId").asText();
        String token = v.path("token").asText();
        assertThat(token).startsWith("cdk_" + keyId + "_").matches("^cdk_[a-z2-7]{12}_[A-Za-z0-9_-]{43}$");
        assertThat(key.has("secretHash")).isFalse();
        assertThat(key.path("name").asText()).isEqualTo("集成脚本");
        assertThat(key.path("access").asText()).isEqualTo("FULL");
        assertThat(key.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(key.path("createdByName").asText()).isEqualTo(userName);
        assertThat(key.path("user").path("username").asText()).isEqualTo(userName);
        assertThat(key.path("expired").asBoolean()).isFalse();

        String listBody = list(user).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        assertThat(listBody).doesNotContain("token").doesNotContain("secretHash");
        JsonNode page = json.readTree(listBody);
        assertThat(page.path("total").asLong()).isEqualTo(1);
        assertThat(page.path("items").get(0).path("keyId").asText()).isEqualTo(keyId);

        String secret = token.substring(("cdk_" + keyId + "_").length());
        String stored = jdbc.queryForObject("select secret_hash from api_key where key_id = ?", String.class, keyId);
        assertThat(stored).isEqualTo(ApiKeyTokens.hash(secret));
    }

    @Test
    void defaults() throws Exception {
        JsonNode key = tree(create(user, body("缺省")).andExpect(status().isCreated())).path("key");
        assertThat(key.path("rateLimit").asInt()).isEqualTo(20);
        Instant expires = Instant.parse(key.path("expiresAt").asText());
        assertThat(Duration.between(Instant.now().plus(Duration.ofDays(365)), expires).abs())
                .isLessThan(Duration.ofMinutes(5));

        ObjectNode b = body("永不过期");
        b.putNull("expiresInDays");
        b.put("rateLimit", 7);
        b.put("access", "READ_ONLY");
        JsonNode k2 = tree(create(user, b).andExpect(status().isCreated())).path("key");
        assertThat(k2.path("expiresAt").isNull()).isTrue();
        assertThat(k2.path("rateLimit").asInt()).isEqualTo(7);
        assertThat(k2.path("access").asText()).isEqualTo("READ_ONLY");

        ObjectNode b3 = body("三十天");
        b3.put("expiresInDays", 30);
        Instant e3 = Instant.parse(tree(create(user, b3).andExpect(status().isCreated())).path("key")
                .path("expiresAt").asText());
        assertThat(Duration.between(Instant.now().plus(Duration.ofDays(30)), e3).abs()).isLessThan(Duration.ofMinutes(5));
    }

    @Test
    void validation() throws Exception {
        ObjectNode noAccess = body("a");
        noAccess.remove("access");
        expectInvalid(noAccess, "access");
        ObjectNode admin = body("a");
        admin.put("access", "ADMIN");
        expectInvalid(admin, "access");
        ObjectNode r0 = body("a");
        r0.put("rateLimit", 0);
        expectInvalid(r0, "rateLimit");
        ObjectNode r1001 = body("a");
        r1001.put("rateLimit", 1001);
        expectInvalid(r1001, "rateLimit");
        ObjectNode e7 = body("a");
        e7.put("expiresInDays", 7);
        expectInvalid(e7, "expiresInDays");
        expectInvalid(body("名".repeat(65)), "name");
        expectInvalid(body("a\tb"), "name");
        expectInvalid(body("  "), "name");
        ObjectNode noName = body("a");
        noName.remove("name");
        expectInvalid(noName, "name");
        ObjectNode extra = body("a");
        extra.put("scope", "x");
        expectError(create(user, extra), 400, "UNKNOWN_FIELD");
        // 64 个码点（含增补平面字符）合法
        create(user, body("😀".repeat(64))).andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("select count(*) from api_key where tenant_id = ?", Integer.class, tenant))
                .isEqualTo(1);
    }

    @Test
    void nameUniqueAmongActive() throws Exception {
        long id = createOk(user, "重名");
        expectError(create(user, body("重名")), 409, "API_KEY_NAME_EXISTS");
        // 其他用户可以同名
        String other = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        createOk(other, "重名");
        revoke(user, id).andExpect(status().isOk());
        createOk(user, "重名");
    }

    @Test
    void nameExistsEnglish() throws Exception {
        createOk(user, "重名");
        create(user, body("重名")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("API_KEY_NAME_EXISTS"))
                .andExpect(jsonPath("$.detail").value("已有同名的密钥"));
        mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, user)
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en")
                        .contentType(MediaType.APPLICATION_JSON).content(body("重名").toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("API_KEY_NAME_EXISTS"))
                .andExpect(jsonPath("$.detail").value("A key with the same name already exists"));
    }

    @Test
    void perUserLimit() throws Exception {
        long uid = userId(userName);
        insertKey(tenant, uid, "已过期", "ACTIVE", Instant.now().minus(Duration.ofDays(1)));
        insertKey(tenant, uid, "已吊销", "REVOKED", null);
        for (int i = 0; i < 9; i++) {
            createOk(user, "k" + i);
        }
        expectError(create(user, body("第十一把")), 409, "TOO_MANY_API_KEYS");
        // 列表中已过期的标 expired
        JsonNode page = tree(mvc.perform(get("/api/v1/me/api-keys").param("size", "20")
                .header(HttpHeaders.AUTHORIZATION, user)).andExpect(status().isOk()));
        assertThat(page.path("total").asLong()).isEqualTo(11);
        assertThat(page.path("items").size()).isEqualTo(11);
        boolean sawExpired = false;
        for (JsonNode k : page.path("items")) {
            if (k.path("name").asText().equals("已过期")) {
                sawExpired = k.path("expired").asBoolean();
            }
        }
        assertThat(sawExpired).isTrue();
    }

    @Test
    void perTenantLimit() throws Exception {
        long other = userId(createUser(tenant, Roles.TENANT_VIEWER, false));
        for (int i = 0; i < 200; i++) {
            insertKey(tenant, other, "seed" + i, "ACTIVE", null);
        }
        expectError(create(user, body("超出租户上限")), 409, "TOO_MANY_API_KEYS");
    }

    @Test
    void revoke() throws Exception {
        long id = createOk(user, "待吊销");
        JsonNode v = tree(revoke(user, id).andExpect(status().isOk()));
        assertThat(v.path("status").asText()).isEqualTo("REVOKED");
        assertThat(v.path("revokedByName").asText()).isEqualTo(userName);
        assertThat(v.path("revokedAt").isNull()).isFalse();
        expectError(revoke(user, id), 409, "API_KEY_REVOKED");

        String other = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        long otherId = createOk(other, "他人的");
        revoke(user, otherId).andExpect(status().isNotFound());
        revoke(user, 999_999_999L).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select status from api_key where id = ?", String.class, otherId))
                .isEqualTo("ACTIVE");
    }

    @Test
    void viewerCanCreate() throws Exception {
        String viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        createOk(viewer, "只读用户的密钥");
        list(viewer).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
    }

    @Test
    void platformAdminAndImpersonationForbidden() throws Exception {
        String platform = bearer(loginAsPlatformAdmin());
        expectError(create(platform, body("平台")), 403, "API_KEY_NOT_ALLOWED");
        expectError(list(platform), 403, "API_KEY_NOT_ALLOWED");

        String enter = mvc.perform(post("/api/v1/platform/tenants/{c}/enter", tenantCode(tenant))
                        .header(HttpHeaders.AUTHORIZATION, platform))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String imp = bearer(JsonPath.read(enter, "$.accessToken"));
        expectError(create(imp, body("代入")), 403, "API_KEY_NOT_ALLOWED");
        expectError(list(imp), 403, "API_KEY_NOT_ALLOWED");
        assertThat(jdbc.queryForObject("select count(*) from api_key where tenant_id = ?", Integer.class, tenant))
                .isZero();
    }

    @Test
    void concurrentCreateRespectsLimit() throws Exception {
        for (int i = 0; i < 9; i++) {
            createOk(user, "pre" + i);
        }
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                String name = "并发" + i;
                Callable<Integer> task = () -> {
                    start.await();
                    return create(user, body(name)).andReturn().getResponse().getStatus();
                };
                results.add(pool.submit(task));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : results) {
                statuses.add(f.get());
            }
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("select count(*) from api_key where user_id = ? and status = 'ACTIVE'",
                Integer.class, userId(userName))).isEqualTo(10);
    }
}
