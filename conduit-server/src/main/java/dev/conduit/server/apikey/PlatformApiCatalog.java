package dev.conduit.server.apikey;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 平台密钥能调用的平台接口（spec 第 3 节），按「方法 + 路径」逐个登记，认证过滤器、平台接口文档与测试共用。没登记的一律拒绝。
 * <p>明确不开放：停用 / 启用 / 删除租户、进入租户、重置租户管理员密码（重置后可登录该租户，等于绕过「不能进入租户」）、
 * 租户用户名单（用户名与邮箱）、单台设备自检计数、平台密钥自身的管理（泄露的密钥不能续命或再造新密钥）。
 * 新增平台接口时必须归类：开放的登记在这里，不开放的列入 {@code PlatformApiKeyIT.CLOSED}，否则该集成测试失败。
 */
public final class PlatformApiCatalog {

    /** 平台接口文档地址（springdoc 分组文档，固定为「文档地址 / 组名」）。 */
    public static final String DOC_PATH = OpenApiCatalog.DOC_PATH + "/" + PlatformApiCatalog.DOC_GROUP;
    /** 平台接口文档的组名。 */
    public static final String DOC_GROUP = "platform";

    /** 一个开放的接口；{@code template} 与控制器的路径模板一致。 */
    public record Entry(String method, String template) {
    }

    private static final String ROOT = "/api/v1/platform";

    /** 全部开放接口。 */
    public static final List<Entry> ENTRIES = List.of(
            new Entry("GET", ROOT + "/overview"),
            new Entry("GET", ROOT + "/overview/status"),
            new Entry("GET", ROOT + "/tenants"),
            new Entry("POST", ROOT + "/tenants"),
            new Entry("PUT", ROOT + "/tenants/{code}"),
            new Entry("GET", ROOT + "/rules-runtime"),
            new Entry("POST", ROOT + "/bus/layout"),
            new Entry("GET", ROOT + "/telemetry/replay"),
            new Entry("POST", ROOT + "/telemetry/replay"),
            new Entry("DELETE", ROOT + "/telemetry/replay"));

    private record Rule(String method, Pattern path) {
    }

    private static final List<Rule> RULES = ENTRIES.stream()
            .map(e -> new Rule(e.method(), Pattern.compile(e.template().replace("{code}", "[^/]+")))).toList();

    private PlatformApiCatalog() {
    }

    /**
     * 平台密钥能否以该方法访问该路径（整段精确匹配，末尾多一个斜杠也不匹配）。
     *
     * @param method HTTP 方法；{@code HEAD} 按 {@code GET} 判断
     * @param path   请求 URI（不含查询串）
     */
    public static boolean allows(String method, String path) {
        if (method == null || path == null) {
            return false;
        }
        String m = "HEAD".equals(method) ? "GET" : method;
        return RULES.stream().anyMatch(r -> r.method().equals(m) && r.path().matcher(path).matches());
    }

    /** 该路径模板上的该方法是否开放（过滤接口文档用）。 */
    static boolean opens(String method, String template) {
        return ENTRIES.contains(new Entry(method, template));
    }
}
