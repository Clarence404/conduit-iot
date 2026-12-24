package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 平台密钥（V0.7-A 补充 spec）：创建与管理规则、只能调登记表内的平台接口、不开放的接口被拒且没有效果、与租户密钥互不越界、
 * 吊销 / 过期 / 创建人停用或改角色下一请求即失效、不绑定租户、限流与调用记录、两份接口文档互不串。
 */
@ExtendWith(OutputCaptureExtension.class)
class PlatformApiKeyIT extends IntegrationTestBase {

    private static final String KEYS = "/api/v1/platform/api-keys";
    private static final String P = "/api/v1/platform";

    /** 明确不对平台密钥开放的平台接口；新增平台接口必须归入这里或 {@link PlatformApiCatalog#ENTRIES}。 */
    private static final Set<String> CLOSED = Set.of(
            "DELETE " + P + "/tenants/{code}", "POST " + P + "/tenants/{code}/disable",
            "POST " + P + "/tenants/{code}/enable", "POST " + P + "/tenants/{code}/enter",
            "GET " + P + "/tenants/{code}/users", "POST " + P + "/tenants/{code}/users/{username}/reset-password",
            "GET " + P + "/rules-runtime/devices/{deviceKey}/counter",
            "GET " + KEYS, "POST " + KEYS, "POST " + KEYS + "/{id}/revoke", "GET " + KEYS + "/{id}/calls");

    @Autowired
    ObjectMapper json;
    @Autowired
    ApiAuditWriter writer;
    @Autowired
    MeterRegistry meters;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    private String admin;

    private record Key(long id, String keyId, String token) {
        String header() {
            return "Bearer " + token;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("delete from platform_api_key");
        admin = bearer(loginAsPlatformAdmin());
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from platform_api_key");
        jdbc.update("update app_user set status = 'ACTIVE', role = 'PLATFORM_ADMIN', tenant_id = null, "
                + "must_change_password = false where username = ?", PLATFORM_ADMIN);
    }

    private ResultActions call(String method, String path, String auth, String body) throws Exception {
        var r = request(HttpMethod.valueOf(method), path).header(HttpHeaders.AUTHORIZATION, auth);
        if (body != null) {
            r.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(r);
    }

    private JsonNode body(ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private Key create(String access, String extra) throws Exception {
        JsonNode v = body(call("POST", KEYS, admin, "{\"name\":\"%s\",\"access\":\"%s\"%s}"
                .formatted(unique("平台密钥"), access, extra)).andExpect(status().isCreated()));
        return new Key(v.path("key").path("id").asLong(), v.path("key").path("keyId").asText(), v.path("token").asText());
    }

    private Key full() throws Exception {
        return create("FULL", "");
    }

    private void denied(ResultActions r, String code) throws Exception {
        r.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(code));
    }

    /** 401 且指标记下的原因正确（响应本身不区分原因）。 */
    private void unauthorized(Key key, String reason) throws Exception {
        var counter = meters.get("conduit.api.platform.auth").tag("result", reason).counter();
        double before = counter.count();
        unauthorized(key);
        assertThat(counter.count() - before).as(reason).isEqualTo(1);
    }

    private void unauthorized(Key key) throws Exception {
        call("GET", P + "/tenants", key.header(), null).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("API_KEY_INVALID"));
    }

    // ---------------------------------------------------------------- 归类

    @Test
    void everyPlatformEndpointIsClassified() {
        Set<String> actual = new TreeSet<>();
        mappings.getHandlerMethods().keySet().forEach(info -> {
            for (String path : info.getPatternValues()) {
                if (path.startsWith(P)) {
                    assertThat(info.getMethodsCondition().getMethods()).as("%s 必须写明 HTTP 方法", path).isNotEmpty();
                    for (RequestMethod m : info.getMethodsCondition().getMethods()) {
                        actual.add(m + " " + path);
                    }
                }
            }
        });
        Set<String> classified = new TreeSet<>(CLOSED);
        PlatformApiCatalog.ENTRIES.forEach(e -> classified.add(e.method() + " " + e.template()));
        assertThat(actual).isEqualTo(classified);
    }

    // ---------------------------------------------------------------- 调用

    @Test
    void fullKeyCallsOpenEndpoints(CapturedOutput output) throws Exception {
        Key key = full();
        for (String path : List.of("/overview", "/tenants", "/rules-runtime", "/telemetry/replay")) {
            call("GET", P + path, key.header(), null).andExpect(status().isOk());
        }
        String code = unique("pk");
        call("POST", P + "/tenants", key.header(), ("{\"code\":\"%s\",\"name\":\"平台密钥开户\",\"admin\":"
                + "{\"username\":\"%s\",\"password\":\"%s\"}}").formatted(code, unique("u"), TEST_PASSWORD))
                .andExpect(status().isCreated());
        call("PUT", P + "/tenants/" + code, key.header(), "{\"name\":\"改名\"}").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select name from tenant where code = ?", String.class, code)).isEqualTo("改名");
        // 到达业务层：扩容参数非法由业务拒绝，而不是密钥规则
        call("POST", P + "/bus/layout", key.header(), "{\"streams\":3}")
                .andExpect(r -> assertThat(r.getResponse().getStatus()).isIn(400, 409));
        call("POST", P + "/telemetry/replay", key.header(), "{\"from\":2,\"to\":1}").andExpect(status().isBadRequest());
        jdbc.update("delete from telemetry_replay_job");
        call("DELETE", P + "/telemetry/replay", key.header(), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REPLAY_NOT_RUNNING"));
        assertThat(output).containsPattern("Platform API key write: keyId=" + key.keyId() + " method=PUT path=\\S+ status=200")
                .doesNotContain(key.token());
        assertThat(TenantContext.get()).isNull();
    }

    @Test
    void closedEndpointsRejectedWithoutEffect() throws Exception {
        Key key = full();
        long tenant = createTenant("pkc-");
        String code = tenantCode(tenant);
        String user = createUser(tenant, Roles.TENANT_ADMIN, false);
        String hash = jdbc.queryForObject("select password_hash from app_user where username = ?", String.class, user);
        for (String endpoint : CLOSED) {
            String[] e = endpoint.split(" ");
            String path = e[1].replace("{code}", code).replace("{username}", user).replace("{deviceKey}", "d1")
                    .replace("{id}", String.valueOf(key.id()));
            denied(call(e[0], path, key.header(), "GET".equals(e[0]) ? null : "{\"password\":\"New-pass-123\"}"),
                    "API_KEY_PATH_NOT_ALLOWED");
        }
        assertThat(jdbc.queryForObject("select status from tenant where id = ?", String.class, tenant)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("select password_hash from app_user where username = ?", String.class, user))
                .isEqualTo(hash);
        assertThat(jdbc.queryForObject("select status from platform_api_key where id = ?", String.class, key.id()))
                .isEqualTo("ACTIVE");
        jdbc.update("update tenant set status = 'DISABLED' where id = ?", tenant);
        denied(call("POST", P + "/tenants/" + code + "/enable", key.header(), null), "API_KEY_PATH_NOT_ALLOWED");
        assertThat(jdbc.queryForObject("select status from tenant where id = ?", String.class, tenant)).isEqualTo("DISABLED");
    }

    @Test
    void keyKindsDoNotCrossOver() throws Exception {
        Key platform = full();
        for (String path : List.of("/api/v1/devices", "/api/v1/me", "/api/v1/users", "/api/v1/api-keys",
                "/api/v1/me/api-keys", "/api/v1/auth/me", P + "/overview/")) {
            denied(call("GET", path, platform.header(), null), "API_KEY_PATH_NOT_ALLOWED");
        }
        long tenant = createTenant("pkt-");
        String jwt = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        String tenantKey = "Bearer " + body(call("POST", "/api/v1/me/api-keys", jwt,
                "{\"name\":\"租户密钥\",\"access\":\"FULL\"}")).path("token").asText();
        for (PlatformApiCatalog.Entry e : PlatformApiCatalog.ENTRIES) {
            denied(call(e.method(), e.template().replace("{code}", "x"), tenantKey, null), "API_KEY_PATH_NOT_ALLOWED");
        }
        denied(call("GET", PlatformApiCatalog.DOC_PATH, tenantKey, null), "API_KEY_PATH_NOT_ALLOWED");
    }

    @Test
    void readOnlyKeyCannotWrite() throws Exception {
        Key key = create("READ_ONLY", "");
        call("GET", P + "/tenants", key.header(), null).andExpect(status().isOk());
        long before = jdbc.queryForObject("select count(*) from tenant", Long.class);
        for (PlatformApiCatalog.Entry e : PlatformApiCatalog.ENTRIES) {
            if (!"GET".equals(e.method())) {
                denied(call(e.method(), e.template().replace("{code}", "default"), key.header(), "{}"), "API_KEY_READ_ONLY");
            }
        }
        assertThat(jdbc.queryForObject("select count(*) from tenant", Long.class)).isEqualTo(before);
    }

    @Test
    void invalidatedOnNextRequest() throws Exception {
        Key revoked = full();
        call("GET", P + "/tenants", revoked.header(), null).andExpect(status().isOk());
        call("POST", KEYS + "/" + revoked.id() + "/revoke", admin, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"));
        unauthorized(revoked, "revoked");
        call("POST", KEYS + "/" + revoked.id() + "/revoke", admin, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("API_KEY_REVOKED"));

        Key expired = full();
        expire(expired);
        unauthorized(expired, "expired");

        Key good = full();
        unauthorized(new Key(0, "", "cdp_" + good.keyId() + "_" + ApiKeyTokens.generate(new SecureRandom()).secret()), "bad_secret");
        unauthorized(new Key(0, "", "cdp_bad"), "malformed");
        unauthorized(new Key(0, "", ApiKeyTokens.generatePlatform(new SecureRandom()).token()), "not_found");
        unauthorized(new Key(0, "", good.token().replace("cdp_", "cdk_")));

        jdbc.update("update app_user set must_change_password = true where username = ?", PLATFORM_ADMIN);
        denied(call("GET", P + "/tenants", good.header(), null), "PASSWORD_CHANGE_REQUIRED");
        jdbc.update("update app_user set must_change_password = false, status = 'DISABLED' where username = ?", PLATFORM_ADMIN);
        unauthorized(good, "user_disabled");
        jdbc.update("update app_user set status = 'ACTIVE', role = 'TENANT_ADMIN', tenant_id = ? where username = ?",
                defaultTenantId(), PLATFORM_ADMIN);
        unauthorized(good, "not_platform_admin");
        jdbc.update("update app_user set role = 'PLATFORM_ADMIN', tenant_id = null where username = ?", PLATFORM_ADMIN);
        call("GET", P + "/tenants", good.header(), null).andExpect(status().isOk());
    }

    private void expire(Key key) {
        jdbc.update("update platform_api_key set created_at = now() - interval '10 days', "
                + "expires_at = now() - interval '1 second' where id = ?", key.id());
    }

    // ---------------------------------------------------------------- 创建与列表

    @Test
    void createDefaultsAndValidation() throws Exception {
        JsonNode v = body(call("POST", KEYS, admin, "{\"name\":\" 巡检 \",\"access\":\"READ_ONLY\"}")
                .andExpect(status().isCreated()));
        assertThat(v.path("token").asText()).matches("cdp_[a-z2-7]{12}_[A-Za-z0-9_-]{43}");
        JsonNode k = v.path("key");
        assertThat(k.path("name").asText()).isEqualTo("巡检");
        assertThat(k.path("rateLimit").asInt()).isEqualTo(10);
        assertThat(k.path("user").path("username").asText()).isEqualTo(PLATFORM_ADMIN);
        assertThat(jdbc.queryForObject("select expires_at - created_at = interval '720 hours' from platform_api_key where id = ?",
                Boolean.class, k.path("id").asLong())).isTrue();
        for (int days : new int[]{7, 60, 90}) {
            create("FULL", ",\"expiresInDays\":" + days);
        }
        for (String extra : List.of(",\"expiresInDays\":null", ",\"expiresInDays\":365", ",\"expiresInDays\":0")) {
            invalid("{\"name\":\"x\",\"access\":\"FULL\"" + extra + "}", "INVALID_REQUEST", "expiresInDays");
        }
        invalid("{\"name\":\"x\",\"access\":\"FULL\",\"rateLimit\":51}", "INVALID_REQUEST", "rateLimit");
        invalid("{\"name\":\"x\",\"access\":\"FULL\",\"rateLimit\":0}", "INVALID_REQUEST", "rateLimit");
        invalid("{\"name\":\" \",\"access\":\"FULL\"}", "INVALID_REQUEST", "name");
        invalid("{\"name\":\"x\",\"access\":\"ALL\"}", "INVALID_REQUEST", "access");
        call("POST", KEYS, admin, "{\"name\":\"x\",\"access\":\"FULL\",\"tenant\":1}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        call("POST", KEYS, admin, "{\"name\":\"巡检\",\"access\":\"FULL\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("API_KEY_NAME_EXISTS"));
        // 列表不含 secret 与哈希
        String list = call("GET", KEYS + "?keyword=巡检", admin, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.maxRateLimit").value(50))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(list).doesNotContain("secret", "hash", v.path("token").asText());
    }

    private void invalid(String body, String code, String path) throws Exception {
        call("POST", KEYS, admin, body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.path").value(path));
    }

    @Test
    void expiredKeysFreeNameAndQuota() throws Exception {
        List<Key> made = new ArrayList<>();
        for (int i = 0; i < PlatformApiKeyService.MAX_KEYS; i++) {
            made.add(full());
        }
        call("POST", KEYS, admin, "{\"name\":\"多一把\",\"access\":\"FULL\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TOO_MANY_API_KEYS"));
        expire(made.get(0));
        String name = jdbc.queryForObject("select name from platform_api_key where id = ?", String.class, made.get(0).id());
        call("POST", KEYS, admin, "{\"name\":\"%s\",\"access\":\"FULL\"}".formatted(name)).andExpect(status().isCreated());
    }

    @Test
    void concurrentCreationStaysWithinLimit() throws Exception {
        for (int i = 0; i < PlatformApiKeyService.MAX_KEYS - 2; i++) {
            full();
        }
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String content = "{\"name\":\"并发%d\",\"access\":\"FULL\"}".formatted(i);
                tasks.add(() -> call("POST", KEYS, admin, content).andReturn().getResponse().getStatus());
            }
            List<Integer> results = new ArrayList<>();
            for (var f : pool.invokeAll(tasks)) {
                results.add(f.get());
            }
            assertThat(results).containsOnly(201, 409);
            assertThat(results.stream().filter(s -> s == 201)).hasSize(2);
        }
    }

    @Test
    void managementOnlyForPlatformAdminLogin() throws Exception {
        long tenant = createTenant("pkm-");
        String jwt = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        denied(call("GET", KEYS, jwt, null), "FORBIDDEN");
        denied(call("POST", KEYS, jwt, "{\"name\":\"x\",\"access\":\"FULL\"}"), "FORBIDDEN");
        String entered = "Bearer " + body(call("POST", P + "/tenants/" + tenantCode(tenant) + "/enter", admin, null))
                .path("accessToken").asText();
        denied(call("POST", KEYS, entered, "{\"name\":\"x\",\"access\":\"FULL\"}"), "FORBIDDEN");
        mvc.perform(request(HttpMethod.GET, KEYS)).andExpect(status().isUnauthorized());
        call("GET", KEYS + "/999999999/calls", admin, null).andExpect(status().isNotFound());
        call("POST", KEYS + "/999999999/revoke", admin, null).andExpect(status().isNotFound());
        call("GET", KEYS + "?status=EXPIRED", admin, null).andExpect(status().isBadRequest());
    }

    // ---------------------------------------------------------------- 限流、审计、约束

    @Test
    void rateLimitedAndAudited() throws Exception {
        Key key = create("READ_ONLY", ",\"rateLimit\":1");
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            statuses.add(call("GET", P + "/tenants?keyword=secretword", key.header(), null).andReturn().getResponse().getStatus());
        }
        assertThat(statuses).contains(200, 429);
        denied(call("POST", P + "/tenants", key.header(), "{}"), "API_KEY_READ_ONLY");
        writer.flush();
        await(() -> jdbc.queryForObject("select count(*) from platform_api_call_log where api_key_id = ?", Long.class,
                key.id()) == 7);
        JsonNode calls = body(call("GET", KEYS + "/" + key.id() + "/calls?status=4xx", admin, null).andExpect(status().isOk()));
        assertThat(calls.path("total").asInt()).isEqualTo(1 + (int) statuses.stream().filter(s -> s == 429).count());
        assertThat(calls.toString()).doesNotContain("secretword");
        assertThat(jdbc.queryForObject("select last_used_at is not null from platform_api_key where id = ?", Boolean.class,
                key.id())).isTrue();
    }

    private static void await(Callable<Boolean> condition) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (!condition.call()) {
            assertThat(System.nanoTime()).as("等待超时").isLessThan(end);
            Thread.sleep(50);
        }
    }

    @Test
    void databaseRefusesLongOrMissingExpiry() throws Exception {
        long id = full().id();
        assertThatThrownBy(() -> jdbc.update("update platform_api_key set expires_at = created_at + interval '2161 hours' where id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("update platform_api_key set expires_at = null where id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("update platform_api_key set rate_limit = 51 where id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // ---------------------------------------------------------------- 接口文档

    @Test
    void platformDocumentIsSeparate() throws Exception {
        String before = call("GET", OpenApiCatalog.DOC_PATH, admin, null).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        Key key = create("READ_ONLY", "");
        JsonNode doc = body(call("GET", PlatformApiCatalog.DOC_PATH, key.header(), null).andExpect(status().isOk()));
        Set<String> operations = new TreeSet<>();
        doc.path("paths").fields().forEachRemaining(p -> p.getValue().fieldNames()
                .forEachRemaining(m -> operations.add(m.toUpperCase() + " " + p.getKey())));
        Set<String> expected = new TreeSet<>();
        PlatformApiCatalog.ENTRIES.forEach(e -> expected.add(e.method() + " " + e.template()));
        assertThat(operations).isEqualTo(expected);
        assertThat(doc.path("info").path("title").asText()).isEqualTo("Conduit IoT 平台接口");
        assertThat(doc.toString()).contains("cdp_").doesNotContain("cdk_", "PasswordRequest", "KeyView");
        String after = call("GET", OpenApiCatalog.DOC_PATH, key.header(), null).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(after).isEqualTo(before).doesNotContain("/api/v1/platform", "cdp_");

        long tenant = createTenant("pkd-");
        String jwt = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        call("GET", PlatformApiCatalog.DOC_PATH, jwt, null).andExpect(status().isForbidden());
        // springdoc 自动开的 YAML 变体与未知分组：任何身份都拿不到
        for (String path : List.of(OpenApiCatalog.DOC_PATH + ".yaml/platform", OpenApiCatalog.DOC_PATH + "/other",
                PlatformApiCatalog.DOC_PATH + ".yaml")) {
            for (String auth : List.of(jwt, admin, key.header())) {
                call("GET", path, auth, null).andExpect(status().isForbidden());
            }
        }
        mvc.perform(request(HttpMethod.GET, PlatformApiCatalog.DOC_PATH)).andExpect(status().isUnauthorized());
    }
}
