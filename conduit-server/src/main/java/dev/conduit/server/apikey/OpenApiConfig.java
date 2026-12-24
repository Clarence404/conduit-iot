package dev.conduit.server.apikey;

import io.swagger.v3.core.util.Json31;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * OpenAPI 文档（V0.7-A spec 第 10 节）：springdoc 按控制器生成，这里补文档信息与密钥认证方案，并按 {@link OpenApiCatalog}
 * 过滤——与认证过滤器同一份清单，清单外的接口（身份、权限、密钥、平台等）不出现在文档里。地址为
 * {@link OpenApiCatalog#DOC_PATH}（配置 {@code springdoc.api-docs.path}，须与之一致）。
 */
@Configuration(proxyBeanMethods = false)
public class OpenApiConfig {

    private static final String SCHEME = "apiKey";

    private static final Pattern SCHEMA_REF = Pattern.compile("#/components/schemas/([^\"]+)\"");

    private static final String PLATFORM_DESCRIPTION = """
            供运维脚本调用的平台接口，只有平台管理员与平台密钥能访问。完整说明见仓库 `docs/platform-api.md`。

            - 认证：请求头 `Authorization: Bearer cdp_…`（平台管理员在「平台密钥」页面创建，完整密钥只显示一次，最长 90 天）。
            - 范围：只有本文档列出的接口；不能进入租户，也不能停用、启用、删除租户。只读密钥不能执行写操作。
            - 限流：响应头 `X-RateLimit-Limit` / `X-RateLimit-Remaining`，超限返回 429 与 `Retry-After`。
            - 错误：`application/problem+json`，用其中的 `code` 字段区分错误。
            """;

    private static final String DESCRIPTION = """
            供第三方系统调用的接口。完整说明见仓库 `docs/open-api.md`。

            - 认证：请求头 `Authorization: Bearer cdk_…`（在「API 密钥」页面创建，完整密钥只显示一次）。
            - 权限：等于密钥所属用户的当前权限；只读密钥不能执行写操作。
            - 限流：响应头 `X-RateLimit-Limit` / `X-RateLimit-Remaining`，超限返回 429 与 `Retry-After`。
            - 错误：`application/problem+json`，用其中的 `code` 字段区分错误。
            """;

    /** 文档信息、服务器地址与全局的密钥认证方案；版本取构建信息，没有时为 {@code v1}。 */
    @Bean
    OpenAPI conduitOpenApi(ObjectProvider<BuildProperties> build) {
        BuildProperties properties = build.getIfAvailable();
        return new OpenAPI()
                .info(new Info().title("Conduit IoT 开放 API")
                        .version(properties == null ? "v1" : properties.getVersion())
                        .description(DESCRIPTION))
                // 固定为相对根路径：springdoc 缺省取请求主机，经反向代理时是内部地址
                .servers(List.of(new Server().url("/").description("请替换为站点地址")))
                .schemaRequirement(SCHEME, new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer")
                        .bearerFormat("cdk_…"))
                .addSecurityItem(new SecurityRequirement().addList(SCHEME));
    }

    /**
     * 删除清单外的路径，再删除不再被任何操作引用的 Tag 与数据结构（springdoc 是先生成全部接口再过滤，
     * 不清理的话清单外接口的请求 / 响应结构仍会留在 {@code components} 里）。
     */
    @Bean
    OpenApiCustomizer openApiCatalogFilter() {
        return openApi -> {
            if (openApi.getPaths() == null) {
                return;
            }
            openApi.getPaths().keySet().removeIf(path -> !OpenApiCatalog.allows(path));
            removeUnusedTags(openApi);
            removeUnusedSchemas(openApi);
        };
    }

    /**
     * 平台接口文档（{@link PlatformApiCatalog#DOC_PATH}）：独立分组，只留 {@link PlatformApiCatalog} 登记的方法与路径。
     * 分组有自己的文档实例，不影响上面的租户接口文档；上面的过滤器也不作用于分组。
     */
    @Bean
    GroupedOpenApi platformOpenApi() {
        return GroupedOpenApi.builder().group(PlatformApiCatalog.DOC_GROUP).pathsToMatch("/api/v1/platform/**")
                .addOpenApiCustomizer(openApi -> {
                    String version = openApi.getInfo() == null ? null : openApi.getInfo().getVersion();
                    openApi.setInfo(new Info().title("Conduit IoT 平台接口").version(version)
                            .description(PLATFORM_DESCRIPTION));
                    openApi.getPaths().forEach((path, item) -> item.readOperationsMap().keySet().stream()
                            .filter(method -> !PlatformApiCatalog.opens(method.name(), path))
                            .forEach(method -> item.operation(method, null)));
                    openApi.getPaths().values().removeIf(item -> item.readOperations().isEmpty());
                    if (openApi.getComponents() != null && openApi.getComponents().getSecuritySchemes() != null) {
                        openApi.getComponents().getSecuritySchemes().put(SCHEME, new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("cdp_…"));
                    }
                    removeUnusedTags(openApi);
                    removeUnusedSchemas(openApi);
                }).build();
    }

    /** 删除不再被任何操作引用的 Tag。 */
    private static void removeUnusedTags(OpenAPI openApi) {
        if (openApi.getTags() == null) {
            return;
        }
        Set<String> used = openApi.getPaths().values().stream()
                .flatMap(item -> item.readOperations().stream())
                .filter(operation -> operation.getTags() != null)
                .flatMap(operation -> operation.getTags().stream())
                .collect(Collectors.toSet());
        openApi.getTags().removeIf(tag -> !used.contains(tag.getName()));
    }

    /** 只保留从剩余路径出发、直接或经其他结构间接引用到的 {@code components.schemas}。 */
    private static void removeUnusedSchemas(OpenAPI openApi) {
        if (openApi.getComponents() == null || openApi.getComponents().getSchemas() == null) {
            return;
        }
        @SuppressWarnings("rawtypes")
        Map<String, Schema> schemas = openApi.getComponents().getSchemas();
        Set<String> reachable = new HashSet<>();
        Deque<Object> pending = new ArrayDeque<>();
        pending.add(openApi.getPaths());
        while (!pending.isEmpty()) {
            Matcher refs = SCHEMA_REF.matcher(Json31.pretty(pending.poll()));
            while (refs.find()) {
                String name = refs.group(1);
                if (reachable.add(name) && schemas.containsKey(name)) {
                    pending.add(schemas.get(name));
                }
            }
        }
        schemas.keySet().retainAll(reachable);
    }
}
