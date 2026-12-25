package dev.conduit.server.apikey;

import dev.conduit.server.web.Localized;
import dev.conduit.server.web.Texts;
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

    /** 分组（{@code @Tag}）在错误目录中的键 {@code openapi.tag.*}；代码里写中文名，输出时按语言替换。 */
    private static final List<String> TAGS = List.of("product", "dashboard", "alarm", "alarmRule", "customer", "overview", "batchJob", "reportSchedule", "reportRun", "replay", "tenant", "site", "organization", "codec", "rulesRuntime", "device", "deviceImport", "deviceExport", "deviceStats", "asset", "telemetry", "project", "configTransfer");
    /** 有说明的分组，键 {@code openapi.tagDescription.*}。 */
    private static final List<String> TAG_DESCRIPTIONS = List.of("replay", "tenant", "rulesRuntime");

    private final Texts texts;

    OpenApiConfig(Texts texts) {
        this.texts = texts;
    }

    /** 版本、服务器地址与全局的密钥认证方案；版本取构建信息，没有时为 {@code v1}。随语言的文字由 {@link #localize} 填。 */
    @Bean
    OpenAPI conduitOpenApi(ObjectProvider<BuildProperties> build) {
        BuildProperties properties = build.getIfAvailable();
        return new OpenAPI()
                .info(new Info().version(properties == null ? "v1" : properties.getVersion()))
                // 固定为相对根路径：springdoc 缺省取请求主机，经反向代理时是内部地址
                .servers(List.of(new Server().url("/")))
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
            localize(openApi, "openapi.title", "openapi.description");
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
                    openApi.setInfo(new Info().version(version));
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
                    localize(openApi, "openapi.platform.title", "openapi.platform.description");
                }).build();
    }

    /**
     * 按当前请求的语言填标题、介绍、服务器说明与分组名。springdoc 在请求线程上生成文档并按 {@code Locale} 分别缓存
     * （语言解析器只产生中文与英文两种），因此每种语言各生成一次。
     */
    private void localize(OpenAPI openApi, String titleKey, String descriptionKey) {
        Localized zh = texts.of(null);
        Localized t = texts.current();
        openApi.getInfo().title(t.get(titleKey)).description(t.get(descriptionKey));
        openApi.setServers(List.of(new Server().url("/").description(t.get("openapi.server"))));
        Map<String, String> names = TAGS.stream().collect(Collectors.toMap(k -> zh.get("openapi.tag." + k),
                k -> t.get("openapi.tag." + k)));
        Map<String, String> descriptions = TAG_DESCRIPTIONS.stream().collect(Collectors.toMap(
                k -> zh.get("openapi.tagDescription." + k), k -> t.get("openapi.tagDescription." + k)));
        if (openApi.getTags() != null) {
            openApi.getTags().forEach(tag -> {
                tag.setName(names.getOrDefault(tag.getName(), tag.getName()));
                if (tag.getDescription() != null) {
                    tag.setDescription(descriptions.getOrDefault(tag.getDescription(), tag.getDescription()));
                }
            });
        }
        openApi.getPaths().values().stream().flatMap(item -> item.readOperations().stream())
                .filter(operation -> operation.getTags() != null)
                .forEach(operation -> operation.setTags(operation.getTags().stream()
                        .map(name -> names.getOrDefault(name, name)).toList()));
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
