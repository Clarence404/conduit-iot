package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.auth.Roles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 密钥调用的审计与调用记录查询接口（V0.7-A spec 第 8 节、第 9 节）。 */
@TestPropertySource(properties = "conduit.api.audit.flush-interval=1h")
class ApiCallsApiIT extends ApiRateLimitTestSupport {

    @Autowired
    ApiAuditWriter writer;

    private long tenant;
    private String adminJwt;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("acl-");
        adminJwt = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
    }

    private int call(String path, Key key) throws Exception {
        return mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + key.token()))
                .andReturn().getResponse().getStatus();
    }

    private JsonNode calls(String base, String jwt, Key key, String query) throws Exception {
        writer.flush();
        return json.readTree(mvc.perform(get(base + "/{id}/calls" + query, key.id())
                        .header(HttpHeaders.AUTHORIZATION, jwt))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static List<Integer> statuses(JsonNode page) {
        List<Integer> out = new ArrayList<>();
        page.path("items").forEach(i -> out.add(i.path("status").asInt()));
        return out;
    }

    /** 限流为 1 的密钥在同一秒内产生 200、403（清单外，不耗额度）、429。 */
    private Key threeCalls() throws Exception {
        Key key = createKey(adminJwt, "FULL", 1);
        Burst b;
        int rounds = 0;
        do {
            jdbc.update("delete from api_call_log where api_key_id = ?", key.id());
            long now = redisMillis();
            while (now % 1000 >= 100) {
                Thread.sleep(10);
                now = redisMillis();
            }
            b = new Burst(now / 1000, List.of());
            assertThat(call("/api/v1/devices?keyword=secretword", key)).isIn(200, 429);
            Thread.sleep(5);
            assertThat(call("/api/v1/users", key)).isEqualTo(403);
            Thread.sleep(5);
            call("/api/v1/devices", key);
            writer.flush();
        } while (redisMillis() / 1000 != b.second() && ++rounds < 5);
        return key;
    }

    @Test
    void recordsPerCall() throws Exception {
        Key key = threeCalls();
        JsonNode page = calls("/api/v1/me/api-keys", adminJwt, key, "");
        assertThat(page.path("total").asInt()).isEqualTo(3);
        assertThat(page.path("size").asInt()).isEqualTo(20);
        assertThat(statuses(page)).containsExactly(429, 403, 200);
        JsonNode first = page.path("items").get(2);
        assertThat(first.path("path").asText()).isEqualTo("/api/v1/devices");
        assertThat(first.path("method").asText()).isEqualTo("GET");
        assertThat(first.path("clientIp").asText()).isNotBlank();
        assertThat(first.path("durationMs").asInt()).isGreaterThanOrEqualTo(0);
        assertThat(first.path("calledAt").asText()).isNotBlank();
        assertThat(page.toString()).doesNotContain("secretword");
    }

    @Test
    void unauthorizedNotAudited() throws Exception {
        Key key = createKey(adminJwt, "FULL", 5);
        writer.flush();
        long before = jdbc.queryForObject("select count(*) from api_call_log", Long.class);
        String bad = "Bearer " + key.token().substring(0, key.token().length() - 43) + "B".repeat(43);
        mvc.perform(get("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, bad))
                .andExpect(status().isUnauthorized());
        assertThat(writer.flush()).isZero();
        assertThat(jdbc.queryForObject("select count(*) from api_call_log", Long.class)).isEqualTo(before);
    }

    @Test
    void statusFilter() throws Exception {
        Key key = threeCalls();
        assertThat(statuses(calls("/api/v1/me/api-keys", adminJwt, key, "?status=4xx"))).containsExactly(429, 403);
        assertThat(statuses(calls("/api/v1/me/api-keys", adminJwt, key, "?status=2xx"))).containsExactly(200);
        assertThat(statuses(calls("/api/v1/me/api-keys", adminJwt, key, "?status=5xx"))).isEmpty();
        JsonNode paged = calls("/api/v1/me/api-keys", adminJwt, key, "?page=2&size=2");
        assertThat(statuses(paged)).containsExactly(200);
        assertThat(paged.path("total").asInt()).isEqualTo(3);
        mvc.perform(get("/api/v1/me/api-keys/{id}/calls?status=3xx", key.id())
                        .header(HttpHeaders.AUTHORIZATION, adminJwt))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void ownership() throws Exception {
        Key key = createKey(adminJwt, "FULL", 5);
        assertThat(call("/api/v1/devices", key)).isEqualTo(200);

        String other = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/me/api-keys/{id}/calls", key.id()).header(HttpHeaders.AUTHORIZATION, other))
                .andExpect(status().isNotFound());
        assertThat(statuses(calls("/api/v1/api-keys", other, key, ""))).containsExactly(200);

        mvc.perform(get("/api/v1/me/api-keys/{id}/calls", key.id())
                        .header(HttpHeaders.AUTHORIZATION, bearer(loginAsPlatformAdmin())))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("API_KEY_NOT_ALLOWED"));

        long otherTenant = createTenant("acm-");
        String stranger = bearer(login(createUser(otherTenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/api-keys/{id}/calls", key.id()).header(HttpHeaders.AUTHORIZATION, stranger))
                .andExpect(status().isNotFound());

        String viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/api-keys/{id}/calls", key.id()).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isForbidden());
    }
}
