package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * OpenAPI 文档（V0.7-A spec 第 10 节）：JWT 与密钥可下载、未认证 401；路径只含开放清单且每个前缀都有覆盖；
 * 不存在可取到未过滤全集的地址；标题、安全方案、服务器地址与中文 Tag。
 */
class OpenApiDocIT extends IntegrationTestBase {

    private static final Set<String> TAGS = Set.of("产品", "编解码器", "设备", "设备导入", "设备统计", "设备导出", "遥测",
            "告警", "告警规则", "批量任务", "组织树", "客户", "项目", "站点", "资产", "仪表盘", "报表计划", "报表运行", "总览", "配置迁移");

    private static final List<String> CLOSED = List.of("/auth", "/me", "/platform", "/users", "/roles", "/api-keys",
            "/members", "/ota/download", "/invitations", "/authorization");

    @Autowired
    ObjectMapper json;

    private long tenant;
    private String adminJwt;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("oad-");
        adminJwt = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
    }

    private MockHttpServletResponse fetch(String path, String authorization) throws Exception {
        var request = get(path);
        if (authorization != null) {
            request.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return mvc.perform(request).andReturn().getResponse();
    }

    private JsonNode doc() throws Exception {
        MockHttpServletResponse response = fetch(OpenApiCatalog.DOC_PATH, adminJwt);
        assertThat(response.getStatus()).isEqualTo(200);
        return json.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private List<String> paths(JsonNode doc) {
        List<String> paths = new ArrayList<>();
        doc.path("paths").fieldNames().forEachRemaining(paths::add);
        assertThat(paths).isNotEmpty();
        return paths;
    }

    @Test
    void servedWithJwtAndKey() throws Exception {
        String body = mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"%s\",\"access\":\"READ_ONLY\"}".formatted(unique("k"))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String key = bearer(json.readTree(body).path("token").asText());

        assertThat(fetch(OpenApiCatalog.DOC_PATH, adminJwt).getStatus()).isEqualTo(200);
        assertThat(fetch(OpenApiCatalog.DOC_PATH, key).getStatus()).isEqualTo(200);
        assertThat(fetch(OpenApiCatalog.DOC_PATH, bearer(loginAsPlatformAdmin())).getStatus()).isEqualTo(200);
        assertThat(fetch(OpenApiCatalog.DOC_PATH, null).getStatus()).isEqualTo(401);
    }

    /**
     * springdoc 自带的 YAML 变体 {@code /api/v1/openapi.json.yaml}（V0.7-A 终审核对实际行为）：shadow 下租户用户 JWT 得到同样经过
     * 过滤的内容；不在开放清单内，密钥 403 {@code API_KEY_PATH_NOT_ALLOWED}；不享受文档地址的单独放行，平台管理员 403；未认证 401。
     */
    @Test
    void yamlVariant() throws Exception {
        String body = mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"%s\",\"access\":\"READ_ONLY\"}".formatted(unique("k"))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String key = bearer(json.readTree(body).path("token").asText());
        String yamlPath = OpenApiCatalog.DOC_PATH + ".yaml";

        MockHttpServletResponse yaml = fetch(yamlPath, adminJwt);
        assertThat(yaml.getStatus()).isEqualTo(200);
        assertThat(yaml.getContentAsString(StandardCharsets.UTF_8)).contains("/api/v1/devices")
                .doesNotContain("/api/v1/platform", "/api/v1/users", "/api/v1/api-keys");
        MockHttpServletResponse byKey = fetch(yamlPath, key);
        assertThat(byKey.getStatus()).isEqualTo(403);
        assertThat(json.readTree(byKey.getContentAsString(StandardCharsets.UTF_8)).path("code").asText())
                .isEqualTo("API_KEY_PATH_NOT_ALLOWED");
        // Security 层的 403 / 401 也带稳定错误码（终审）
        MockHttpServletResponse platform = fetch(yamlPath, bearer(loginAsPlatformAdmin()));
        assertThat(platform.getStatus()).isEqualTo(403);
        assertThat(json.readTree(platform.getContentAsString(StandardCharsets.UTF_8)).path("code").asText())
                .isEqualTo("FORBIDDEN");
        MockHttpServletResponse anonymous = fetch(yamlPath, null);
        assertThat(anonymous.getStatus()).isEqualTo(401);
        assertThat(json.readTree(anonymous.getContentAsString(StandardCharsets.UTF_8)).path("code").asText())
                .isEqualTo("UNAUTHENTICATED");
    }

    @Test
    void pathsSubsetOfCatalog() throws Exception {
        assertThat(paths(doc())).allSatisfy(path -> assertThat(OpenApiCatalog.allows(path)).as(path).isTrue());
    }

    @Test
    void everyPrefixCovered() throws Exception {
        List<String> paths = paths(doc());
        assertThat(OpenApiCatalog.PREFIXES).hasSize(21).allSatisfy(prefix -> {
            String root = "/api/v1/" + prefix;
            assertThat(paths).as(prefix).anyMatch(p -> p.equals(root) || p.startsWith(root + "/"));
        });
    }

    @Test
    void closedNeverListed() throws Exception {
        for (String path : paths(doc())) {
            assertThat(CLOSED).as(path).noneMatch(path::contains);
        }
    }

    @Test
    void noUnfilteredSpecReachable() throws Exception {
        for (String path : List.of("/v3/api-docs", "/v3/api-docs/x", "/v3/api-docs.yaml")) {
            for (String authorization : new String[] {null, adminJwt, bearer(loginAsPlatformAdmin())}) {
                assertThat(fetch(path, authorization).getStatus()).as(path).isIn(401, 403, 404);
            }
        }
        for (String authorization : List.of(adminJwt, bearer(loginAsPlatformAdmin()))) {
            MockHttpServletResponse yaml = fetch(OpenApiCatalog.DOC_PATH + ".yaml", authorization);
            if (yaml.getStatus() == 200) {
                assertThat(yaml.getContentAsString(StandardCharsets.UTF_8))
                        .contains("/api/v1/devices").doesNotContain("/platform", "/users");
            }
        }
    }

    /** 被过滤掉的接口的数据结构也不得残留在 components 里。 */
    @Test
    void noOrphanSchemas() throws Exception {
        JsonNode doc = doc();
        String text = json.writeValueAsString(doc);
        List<String> schemas = new ArrayList<>();
        doc.path("components").path("schemas").fieldNames().forEachRemaining(schemas::add);
        assertThat(schemas).isNotEmpty().allSatisfy(name ->
                assertThat(text).contains("\"#/components/schemas/" + name + "\""));
        // 清单外接口的结构被清掉，清单内引用的（含嵌套引用）仍在；同名结构没有被清单外的顶替
        assertThat(schemas).doesNotContain("LoginRequest", "CreateTenantRequest", "UserItem").contains("DeviceView", "UserRef");
        assertThat(doc.path("components").path("schemas").path("CreateRequest").path("properties").has("stagingId")).isTrue();
        Set<String> referenced = new LinkedHashSet<>();
        doc.findValuesAsText("$ref").forEach(ref -> referenced.add(ref.substring(ref.lastIndexOf('/') + 1)));
        assertThat(schemas).containsAll(referenced);
    }

    @Test
    void metadata() throws Exception {
        JsonNode doc = doc();
        assertThat(doc.path("info").path("title").asText()).isEqualTo("Conduit IoT 开放 API");
        assertThat(doc.path("info").path("version").asText()).isNotBlank();
        assertThat(doc.path("info").path("description").asText())
                .contains("Authorization: Bearer cdk_", "X-RateLimit-Limit", "problem+json", "code", "docs/guides/zh/open-api.md");
        JsonNode scheme = doc.path("components").path("securitySchemes").path("apiKey");
        assertThat(scheme.path("type").asText()).isEqualTo("http");
        assertThat(scheme.path("scheme").asText()).isEqualTo("bearer");
        assertThat(scheme.path("bearerFormat").asText()).isEqualTo("cdk_…");
        assertThat(doc.path("security")).hasSize(1);
        assertThat(doc.path("security").get(0).has("apiKey")).isTrue();
        assertThat(doc.path("servers")).hasSize(1);
        assertThat(doc.path("servers").get(0).path("url").asText()).isEqualTo("/");
    }

    @Test
    void tagsChinese() throws Exception {
        JsonNode doc = doc();
        assertThat(doc.path("paths").path("/api/v1/devices").path("get").path("tags").get(0).asText()).isEqualTo("设备");
        Set<String> used = new LinkedHashSet<>();
        doc.path("paths").fields().forEachRemaining(path -> path.getValue().fields().forEachRemaining(operation -> {
            JsonNode tags = operation.getValue().path("tags");
            assertThat(tags).as(operation.getKey() + " " + path.getKey()).hasSize(1);
            used.add(tags.get(0).asText());
        }));
        assertThat(used).containsExactlyInAnyOrderElementsOf(TAGS);
        doc.path("tags").forEach(tag -> assertThat(used).contains(tag.path("name").asText()));
    }

    /** 标题、介绍与分组名随 Accept-Language；两种语言各自缓存、互不影响，路径与数据结构相同（国际化 B）。 */
    @Test
    void localizedByRequestLanguage() throws Exception {
        String before = fetch(OpenApiCatalog.DOC_PATH, adminJwt).getContentAsString(StandardCharsets.UTF_8);
        String english = mvc.perform(get(OpenApiCatalog.DOC_PATH).header(HttpHeaders.AUTHORIZATION, adminJwt)
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String after = fetch(OpenApiCatalog.DOC_PATH, adminJwt).getContentAsString(StandardCharsets.UTF_8);

        assertThat(after).isEqualTo(before);
        assertThat(english).doesNotContainPattern("[\\u3000-\\u303f\\u4e00-\\u9fff\\uff00-\\uffef]");
        JsonNode en = json.readTree(english);
        JsonNode zh = json.readTree(before);
        assertThat(en.path("info").path("title").asText()).isEqualTo("Conduit IoT Open API");
        assertThat(en.path("tags").findValuesAsText("name")).hasSameSizeAs(zh.path("tags").findValuesAsText("name"));
        assertThat(paths(en)).containsExactlyElementsOf(paths(zh));
        assertThat(en.path("components")).isEqualTo(zh.path("components"));

        String platform = mvc.perform(get(PlatformApiCatalog.DOC_PATH)
                        .header(HttpHeaders.AUTHORIZATION, bearer(loginAsPlatformAdmin()))
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(platform).contains("Conduit IoT Platform API")
                .doesNotContainPattern("[\\u3000-\\u303f\\u4e00-\\u9fff\\uff00-\\uffef]");
    }
}
