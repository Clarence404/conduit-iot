package dev.conduit.server.apikey;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 开放接口清单（V0.7-A spec 第 6 节）：API 密钥能访问的业务接口只在这里登记一处，认证过滤器、OpenAPI 文档过滤与测试共用。
 * <p>开放 = {@code /api/v1/} 之后的部分等于某个前缀、或以「前缀 + {@code /}」开头；清单内另排除项目成员管理
 * {@code projects/{code}/members} 及其下（属于身份管理）。清单外的一律拒绝：密钥不能管理身份、权限与密钥本身，
 * 防止泄露的密钥自我扩权或续命（{@code auth}、{@code me}、{@code api-keys}、{@code platform}、{@code users}、{@code roles}、
 * {@code authorization}、{@code invitations}、{@code ota/download} 等）。
 * <p>{@link #allows} 只做字符串前缀判断，同时适用于请求 URI 与 OpenAPI 路径模板（{@code /api/v1/projects/{code}}）。
 * 请求 URI 中的路径变形（{@code ..}、编码的 {@code .} {@code /} {@code \}、分号、{@code %25}）由 Spring Security 的
 * StrictHttpFirewall 在进入过滤链之前以 400 拒绝。
 */
public final class OpenApiCatalog {

    /** 开放前缀（{@code /api/v1/} 之后），顺序与 spec 一致。 */
    public static final List<String> PREFIXES = List.of("products", "codecs", "devices", "device-imports",
            "device-stats", "device-exports", "telemetry", "alarms", "alarm-rules", "batch-jobs", "organization",
            "customers", "projects", "sites", "assets", "dashboards", "report-schedules", "report-runs", "overview",
            "config-export", "config-import");

    /** OpenAPI 文档地址：不在清单内，但认证过滤器对它单独放行（已认证的密钥可下载）。 */
    public static final String DOC_PATH = "/api/v1/openapi.json";

    private static final String API_ROOT = "/api/v1/";
    private static final Pattern PROJECT_MEMBERS = Pattern.compile("^projects/[^/]+/members(/.*)?$");

    private OpenApiCatalog() {
    }

    /**
     * 路径是否在开放清单内。
     *
     * @param path 请求 URI（{@code getRequestURI()}，不含查询串）或 OpenAPI 路径模板
     * @return 不以 {@code /api/v1/} 开头、不匹配任何前缀或属于项目成员管理时为 false
     */
    public static boolean allows(String path) {
        if (path == null || !path.startsWith(API_ROOT)) {
            return false;
        }
        String rest = path.substring(API_ROOT.length());
        if (PROJECT_MEMBERS.matcher(rest).matches()) {
            return false;
        }
        for (String prefix : PREFIXES) {
            if (rest.equals(prefix) || rest.startsWith(prefix + "/")) {
                return true;
            }
        }
        return false;
    }
}
