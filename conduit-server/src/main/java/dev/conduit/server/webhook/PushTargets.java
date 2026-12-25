package dev.conduit.server.webhook;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.organization.Project;
import dev.conduit.server.organization.ProjectMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.webhook.WebhookDtos.ScopeRequest;
import dev.conduit.server.webhook.WebhookDtos.ScopeView;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Pattern;

/** 事件推送与数据转发共用的字段校验：名称、范围、HTTP 地址与请求头。 */
@Component
public class PushTargets {

    static final int MAX_NAME = 64;
    static final int MAX_URL = 1024;
    static final int MAX_AUTHORIZATION = 2048;
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\u2028\\u2029]");
    private static final Pattern HEADER_VALUE = Pattern.compile("[\\x20-\\x7e]+");

    /** 解析后的范围，都空 = 全租户。 */
    public record Scope(Long projectId, Long siteId) {
    }

    private final ProjectMapper projects;
    private final SiteMapper sites;
    private final WebhookHttpClient client;

    public PushTargets(ProjectMapper projects, SiteMapper sites, WebhookHttpClient client) {
        this.projects = projects;
        this.sites = sites;
        this.client = client;
    }

    /** 名称：去首尾空白后 1～64 个字符，不含控制字符。 */
    public static String name(String raw) {
        String name = raw == null ? "" : raw.strip();
        int length = name.codePointCount(0, name.length());
        if (length < 1 || length > MAX_NAME || CONTROL.matcher(name).find()) {
            throw ApiException.badRequest("INVALID_REQUEST", "pushName", MAX_NAME).with("path", "name");
        }
        return name;
    }

    /** 含控制字符或行 / 段分隔符。 */
    public static boolean hasControl(String v) {
        return CONTROL.matcher(v).find();
    }

    /**
     * 范围编码换成 id。
     *
     * @param required 修改时必填，全租户须显式写 {@code {"type":"TENANT"}}
     */
    public Scope scope(ScopeRequest scope, boolean required) {
        Long project = null;
        Long site = null;
        if (scope == null || (scope.type() == null && scope.projectCode() == null && scope.siteCode() == null)) {
            if (required) {
                throw ApiException.badRequest("INVALID_REQUEST", "scopeRequired", "{\"type\":\"TENANT\"}").with("path", "scope");
            }
        } else {
            String type = scope.type() != null ? scope.type() : scope.projectCode() != null ? "PROJECT" : "SITE";
            boolean consistent = switch (type) {
                case "TENANT" -> scope.projectCode() == null && scope.siteCode() == null;
                case "PROJECT" -> scope.projectCode() != null && scope.siteCode() == null;
                case "SITE" -> scope.siteCode() != null && scope.projectCode() == null;
                default -> throw ApiException.badRequest("INVALID_REQUEST", "scopeType").with("path", "scope.type");
            };
            if (!consistent) {
                throw ApiException.badRequest("INVALID_REQUEST", "scopeMismatch").with("path", "scope");
            }
            // 权限是租户级的，不再按范围过滤
            if (type.equals("PROJECT")) {
                Project p = AuthorizationContext.unscoped(() -> projects.selectOne(new LambdaQueryWrapper<Project>()
                        .eq(Project::getCode, scope.projectCode())));
                project = p == null ? null : p.getId();
            } else if (type.equals("SITE")) {
                Site s = AuthorizationContext.unscoped(() -> sites.selectOne(new LambdaQueryWrapper<Site>()
                        .eq(Site::getCode, scope.siteCode())));
                site = s == null ? null : s.getId();
            }
            if (!type.equals("TENANT") && project == null && site == null) {
                throw ApiException.of(HttpStatus.NOT_FOUND, "SCOPE_NOT_FOUND", "manage");
            }
        }
        return new Scope(project, site);
    }

    /** 范围视图。 */
    public ScopeView scopeView(Long projectId, Long siteId) {
        ScopeView scope = new ScopeView("TENANT", null, null);
        if (siteId != null) {
            Site s = AuthorizationContext.unscoped(() -> sites.selectById(siteId));
            scope = new ScopeView("SITE", s == null ? null : s.getCode(), s == null ? null : s.getName());
        } else if (projectId != null) {
            Project p = AuthorizationContext.unscoped(() -> projects.selectById(projectId));
            scope = new ScopeView("PROJECT", p == null ? null : p.getCode(), p == null ? null : p.getName());
        }
        return scope;
    }

    /** 地址格式校验与预检（连接时还会再查一次）。 */
    public URI uri(String raw) {
        URI uri;
        try {
            uri = raw == null || raw.length() > MAX_URL ? null : new URI(raw.strip());
        } catch (URISyntaxException e) {
            uri = null;
        }
        if (uri == null || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw ApiException.badRequest("WEBHOOK_URL_INVALID").with("path", "url");
        }
        String problem = client.precheck(uri);
        if (problem != null) {
            throw ApiException.badRequest(problem.equals(WebhookHttpClient.DNS_FAILED) ? "WEBHOOK_URL_UNRESOLVED"
                    : "WEBHOOK_URL_BLOCKED").with("path", "url");
        }
        return uri;
    }

    /** null = 保持，空串 = 清除，其余须是合法的请求头值（防头部注入）。 */
    public static String authorization(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String v = raw.strip();
        if (v.isEmpty() || v.length() > MAX_AUTHORIZATION || !HEADER_VALUE.matcher(v).matches()) {
            throw ApiException.badRequest("INVALID_REQUEST", "pushAuthorization", MAX_AUTHORIZATION).with("path", "authorization");
        }
        return v;
    }
}
