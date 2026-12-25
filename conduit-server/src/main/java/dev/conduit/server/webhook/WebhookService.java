package dev.conduit.server.webhook;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.organization.Project;
import dev.conduit.server.organization.ProjectMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import dev.conduit.server.webhook.WebhookCrypto.UnreadableException;
import dev.conduit.server.webhook.WebhookCrypto.Use;
import dev.conduit.server.webhook.WebhookDtos.DeliveryDetail;
import dev.conduit.server.webhook.WebhookDtos.DeliveryView;
import dev.conduit.server.webhook.WebhookDtos.ResendResult;
import dev.conduit.server.webhook.WebhookDtos.SaveRequest;
import dev.conduit.server.webhook.WebhookDtos.ScopeRequest;
import dev.conduit.server.webhook.WebhookDtos.ScopeView;
import dev.conduit.server.webhook.WebhookDtos.SecretView;
import dev.conduit.server.webhook.WebhookDtos.TestResult;
import dev.conduit.server.webhook.WebhookDtos.WebhookView;
import dev.conduit.server.webhook.WebhookHttpClient.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 数据推送的管理（V0.7-B spec 第 6、7 节）。权限在网关与路径矩阵判断（租户级 push.manage），这里只处理当前租户。
 * 签名密钥与 Authorization 只写不读；日志只记 id、名称、主机名与操作人，不记完整地址（可能带令牌参数）。
 */
@Service
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);

    static final int MAX_PER_TENANT = 10;
    static final int MAX_NAME = 64;
    private static final int DELETE_BATCH = 5000;
    static final int MAX_URL = 1024;
    static final int MAX_AUTHORIZATION = 2048;
    /** 重新生成密钥后旧密钥继续签名的时长。 */
    static final Duration SECRET_OVERLAP = Duration.ofHours(24);
    static final Duration TEST_INTERVAL = Duration.ofSeconds(5);
    /** 重新发送后的有效期（同新事件）。 */
    static final Duration RESEND_TTL = Duration.ofHours(72);
    private static final Set<String> SEVERITIES = Set.of("CRITICAL", "MAJOR", "MINOR");
    private static final Set<String> STATUSES = Set.of(WebhookDelivery.PENDING, WebhookDelivery.SENT,
            WebhookDelivery.FAILED, WebhookDelivery.ABANDONED);
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\u2028\\u2029]");
    private static final Pattern HEADER_VALUE = Pattern.compile("[\\x20-\\x7e]+");

    private final WebhookMapper webhooks;
    private final WebhookDeliveryMapper deliveries;
    private final ProjectMapper projects;
    private final SiteMapper sites;
    private final DeviceMapper devices;
    private final TenantMapper tenants;
    private final WebhookCrypto crypto;
    private final WebhookHttpClient client;
    private final WebhookDispatcher dispatcher;
    private final WebhookPayloads payloads;
    private final TransactionTemplate tx;
    private final Clock clock;

    public WebhookService(WebhookMapper webhooks, WebhookDeliveryMapper deliveries, ProjectMapper projects,
                          SiteMapper sites, DeviceMapper devices, TenantMapper tenants, WebhookCrypto crypto,
                          WebhookHttpClient client, WebhookDispatcher dispatcher, WebhookPayloads payloads,
                          TransactionTemplate tx, Clock clock) {
        this.webhooks = webhooks;
        this.deliveries = deliveries;
        this.projects = projects;
        this.sites = sites;
        this.devices = devices;
        this.tenants = tenants;
        this.crypto = crypto;
        this.client = client;
        this.dispatcher = dispatcher;
        this.payloads = payloads;
        this.tx = tx;
        this.clock = clock;
    }

    /** 校验后的字段。 */
    private record Fields(String name, URI uri, boolean onAlarm, boolean onHandling, boolean onPresence,
                          List<String> severities, Long projectId, Long siteId) {
    }

    /** 本租户全部推送（最多 10 个，不分页），按名称排序。 */
    public List<WebhookView> list() {
        return webhooks.selectList(new LambdaQueryWrapper<Webhook>().orderByAsc(Webhook::getName)).stream()
                .map(this::view).toList();
    }

    /** 详情；不存在 404。 */
    public WebhookView get(long id) {
        return view(require(id));
    }

    /** 新建（缺省启用），返回视图与只出现一次的签名密钥。 */
    public SecretView create(AuthPrincipal actor, SaveRequest r) {
        Fields f = fields(r, false);
        String authorization = authorization(r.authorization());
        long tenant = TenantContext.require();
        String secret = crypto.newSecret();
        Webhook w = new Webhook();
        w.setTenantId(tenant);
        w.setName(f.name());
        w.setUrl(f.uri().toString());
        w.setOnAlarm(f.onAlarm());
        w.setOnHandling(f.onHandling());
        w.setOnPresence(f.onPresence());
        w.setSeverities(f.severities());
        w.setScopeProjectId(f.projectId());
        w.setScopeSiteId(f.siteId());
        w.setSecretEnc(crypto.encrypt(tenant, Use.SECRET, secret));
        w.setAuthorizationEnc(authorization == null || authorization.isEmpty() ? null
                : crypto.encrypt(tenant, Use.AUTHORIZATION, authorization));
        w.setCreatedByName(actor.username());
        w.setUpdatedByName(actor.username());
        try {
            tx.executeWithoutResult(status -> {
                tenants.lockById(tenant);
                if (webhooks.selectCount(null) >= MAX_PER_TENANT) {
                    throw ApiException.conflict("TOO_MANY_WEBHOOKS", null, MAX_PER_TENANT);
                }
                webhooks.insert(w);
            });
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("WEBHOOK_NAME_EXISTS");
        }
        audit("created", w.getId(), f.name(), f.uri(), actor);
        return new SecretView(get(w.getId()), secret);
    }

    /**
     * 修改（整体替换）。换了目标主机而库里存有 Authorization 时，必须同时重新填写或清除：否则能改推送的人可以把别人填的凭据
     * 发到自己的服务器上读出来。改动后清除异常状态，积压立即重试。
     */
    public WebhookView update(AuthPrincipal actor, long id, SaveRequest r) {
        Fields f = fields(r, true);
        String authorization = authorization(r.authorization());
        Webhook old = require(id);
        if (r.expectedVersion() == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "expectedVersionRequired").with("path", "expectedVersion");
        }
        if (!r.expectedVersion().equals(old.getVersion())) {
            throw versionConflict(old);
        }
        URI before = URI.create(old.getUrl());
        boolean sameTarget = before.getScheme().equalsIgnoreCase(f.uri().getScheme())
                && before.getHost().equalsIgnoreCase(f.uri().getHost()) && port(before) == port(f.uri());
        if (!sameTarget && old.getAuthorizationEnc() != null && authorization == null) {
            throw ApiException.badRequest("WEBHOOK_AUTHORIZATION_REQUIRED").with("path", "authorization");
        }
        String sealed = authorization == null ? old.getAuthorizationEnc() : authorization.isEmpty() ? null
                : crypto.encrypt(old.getTenantId(), Use.AUTHORIZATION, authorization);
        int n;
        try {
            n = webhooks.update(null, new LambdaUpdateWrapper<Webhook>().eq(Webhook::getId, id)
                    .eq(Webhook::getVersion, r.expectedVersion())
                    .set(Webhook::getName, f.name()).set(Webhook::getUrl, f.uri().toString())
                    .set(Webhook::getOnAlarm, f.onAlarm()).set(Webhook::getOnHandling, f.onHandling())
                    .set(Webhook::getOnPresence, f.onPresence())
                    .set(Webhook::getSeverities, f.severities(), "typeHandler=dev.conduit.server.alarm.StringListArrayTypeHandler")
                    .set(Webhook::getScopeProjectId, f.projectId()).set(Webhook::getScopeSiteId, f.siteId())
                    .set(Webhook::getAuthorizationEnc, sealed).set(Webhook::getUpdatedByName, actor.username())
                    .setSql("version = version + 1, updated_at = now(), consecutive_failures = 0, probe_at = null"));
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("WEBHOOK_NAME_EXISTS");
        }
        if (n == 0) {
            throw versionConflict(require(id));
        }
        wake(id);
        audit("updated", id, f.name(), f.uri(), actor);
        return get(id);
    }

    /** 删除推送与全部记录：先停用使告警不再写入，再分批删记录，最后删推送。 */
    public void delete(AuthPrincipal actor, long id) {
        Webhook w = require(id);
        webhooks.update(null, new LambdaUpdateWrapper<Webhook>().eq(Webhook::getId, id).set(Webhook::getEnabled, false));
        while (deliveries.deleteBatch(w.getTenantId(), id, DELETE_BATCH) == DELETE_BATCH) {
            // 继续删下一批
        }
        webhooks.deleteById(id);
        audit("deleted", id, w.getName(), URI.create(w.getUrl()), actor);
    }

    /** 启用：停用期间的事件不补。已启用时不变。 */
    public WebhookView enable(AuthPrincipal actor, long id) {
        return toggle(actor, id, true);
    }

    /** 停用：不再产生新记录，未发的记为已放弃。 */
    public WebhookView disable(AuthPrincipal actor, long id) {
        return toggle(actor, id, false);
    }

    private WebhookView toggle(AuthPrincipal actor, long id, boolean enabled) {
        Webhook w = require(id);
        if (w.getEnabled() != enabled) {
            tx.executeWithoutResult(status -> {
                webhooks.update(null, new LambdaUpdateWrapper<Webhook>().eq(Webhook::getId, id)
                        .set(Webhook::getEnabled, enabled).set(Webhook::getUpdatedByName, actor.username())
                        .setSql("version = version + 1, updated_at = now(), consecutive_failures = 0, probe_at = null"));
                if (!enabled) {
                    deliveries.update(null, pending(id).set(WebhookDelivery::getStatus, WebhookDelivery.ABANDONED)
                            .set(WebhookDelivery::getError, "DISABLED").set(WebhookDelivery::getFinishedAt, now()));
                }
            });
            audit(enabled ? "enabled" : "disabled", id, w.getName(), URI.create(w.getUrl()), actor);
        }
        return get(id);
    }

    /** 重新生成签名密钥：旧密钥 24 小时内继续一起签名（解不开的旧密钥直接作废）；同时结束异常、重试积压。 */
    public SecretView rotateSecret(AuthPrincipal actor, long id) {
        Webhook w = require(id);
        String secret = crypto.newSecret();
        boolean readable;
        try {
            crypto.decrypt(w.getTenantId(), Use.SECRET, w.getSecretEnc());
            readable = true;
        } catch (UnreadableException e) {
            readable = false;
        }
        webhooks.update(null, new LambdaUpdateWrapper<Webhook>().eq(Webhook::getId, id)
                .set(Webhook::getSecretEnc, crypto.encrypt(w.getTenantId(), Use.SECRET, secret))
                .set(Webhook::getPrevSecretEnc, readable ? w.getSecretEnc() : null)
                .set(Webhook::getPrevSecretUntil, readable ? now().plus(SECRET_OVERLAP) : null)
                .set(Webhook::getUpdatedByName, actor.username())
                .setSql("version = version + 1, updated_at = now(), consecutive_failures = 0, probe_at = null"));
        wake(id);
        audit("secret rotated", id, w.getName(), URI.create(w.getUrl()), actor);
        return new SecretView(get(id), secret);
    }

    /** 当场发一条测试消息并记入推送记录；成功时结束异常、放行积压，失败不影响状态。每个推送 5 秒一次。 */
    public TestResult test(AuthPrincipal actor, long id) {
        Webhook w = require(id);
        OffsetDateTime now = now();
        if (webhooks.update(null, new LambdaUpdateWrapper<Webhook>().eq(Webhook::getId, id)
                .and(q -> q.isNull(Webhook::getLastTestAt).or().le(Webhook::getLastTestAt, now.minus(TEST_INTERVAL)))
                .set(Webhook::getLastTestAt, now)) == 0) {
            throw ApiException.of(HttpStatus.TOO_MANY_REQUESTS, "WEBHOOK_TEST_TOO_FREQUENT");
        }
        String secret;
        String previous;
        String authorization;
        try {
            secret = crypto.decrypt(w.getTenantId(), Use.SECRET, w.getSecretEnc());
            previous = w.getPrevSecretUntil() != null && w.getPrevSecretUntil().isAfter(now)
                    ? crypto.decrypt(w.getTenantId(), Use.SECRET, w.getPrevSecretEnc()) : null;
            authorization = crypto.decrypt(w.getTenantId(), Use.AUTHORIZATION, w.getAuthorizationEnc());
        } catch (UnreadableException e) {
            throw ApiException.conflict("WEBHOOK_SECRET_UNREADABLE");
        }
        UUID uid = UUID.randomUUID();
        String body = payloads.test(uid, now, tenants.selectById(w.getTenantId()).getCode());
        Result r = dispatcher.post(URI.create(w.getUrl()), secret, previous, authorization, uid.toString(),
                WebhookPayloads.TEST, body);
        OffsetDateTime done = now();
        WebhookDelivery d = new WebhookDelivery();
        d.setUid(uid);
        d.setTenantId(w.getTenantId());
        d.setWebhookId(id);
        d.setEvent(WebhookPayloads.TEST);
        d.setOrderKey("test:" + uid);
        d.setOccurredAt(now);
        d.setBody(body);
        d.setStatus(r.ok() ? WebhookDelivery.SENT : WebhookDelivery.FAILED);
        d.setAttempts(1);
        d.setNextAttemptAt(done);
        d.setLastAttemptAt(now);
        d.setExpiresAt(done);
        d.setError(r.error());
        d.setHttpStatus(r.httpStatus());
        d.setDurationMs(r.durationMs());
        d.setFinishedAt(done);
        deliveries.insert(d);
        if (r.ok()) {
            webhooks.update(null, new LambdaUpdateWrapper<Webhook>().eq(Webhook::getId, id)
                    .setSql("consecutive_failures = 0, probe_at = null, last_error = null")
                    .set(Webhook::getLastSuccessAt, done).set(Webhook::getLastResultAt, done)
                    .set(Webhook::getLastHttpStatus, r.httpStatus()));
            if (w.getProbeAt() != null) {
                wake(id);
            }
        }
        audit("tested", id, w.getName(), URI.create(w.getUrl()), actor);
        return new TestResult(r.ok(), r.httpStatus(), r.error(), r.durationMs());
    }

    /** 推送记录，新的在前；不含报文。 */
    public PageView<DeliveryView> deliveries(long id, String status, int page, int size) {
        require(id);
        if (status != null && !STATUSES.contains(status)) {
            throw ApiException.badRequest("INVALID_REQUEST", "pushStatus").with("path", "status");
        }
        IPage<WebhookDelivery> rows = deliveries.selectPage(new Page<>(page, size), new LambdaQueryWrapper<WebhookDelivery>()
                .select(WebhookDelivery.class, c -> !c.getColumn().equals("body"))
                .eq(WebhookDelivery::getWebhookId, id).eq(status != null, WebhookDelivery::getStatus, status)
                .orderByDesc(WebhookDelivery::getId));
        Map<Long, String> keys = deviceKeys(rows.getRecords());
        return WebhookDtos.page(rows.getRecords().stream().map(d -> view(d, keys)).toList(), rows.getTotal(), page, size);
    }

    /** 单条记录与发出的报文。 */
    public DeliveryDetail delivery(long id, long deliveryId) {
        WebhookDelivery d = requireDelivery(id, deliveryId);
        return new DeliveryDetail(view(d, deviceKeys(List.of(d))), d.getBody());
    }

    /** 重新发送一条失败或已放弃的记录：编号与报文不变，次数重新计。 */
    public DeliveryView resend(AuthPrincipal actor, long id, long deliveryId) {
        Webhook w = requireEnabled(id);
        WebhookDelivery d = requireDelivery(id, deliveryId);
        if (WebhookPayloads.TEST.equals(d.getEvent()) || deliveries.update(null, again(id)
                .eq(WebhookDelivery::getId, deliveryId)
                .in(WebhookDelivery::getStatus, WebhookDelivery.FAILED, WebhookDelivery.ABANDONED)) == 0) {
            throw ApiException.conflict("WEBHOOK_DELIVERY_STATE");
        }
        audit("resend 1", id, w.getName(), URI.create(w.getUrl()), actor);
        return delivery(id, deliveryId).delivery();
    }

    /** 重新发送全部失败的记录（不含已放弃与测试）。 */
    public ResendResult resendFailed(AuthPrincipal actor, long id) {
        Webhook w = requireEnabled(id);
        int n = deliveries.update(null, again(id).eq(WebhookDelivery::getStatus, WebhookDelivery.FAILED)
                .ne(WebhookDelivery::getEvent, WebhookPayloads.TEST));
        audit("resend " + n, id, w.getName(), URI.create(w.getUrl()), actor);
        return new ResendResult(n);
    }

    private LambdaUpdateWrapper<WebhookDelivery> again(long id) {
        OffsetDateTime now = now();
        return new LambdaUpdateWrapper<WebhookDelivery>().eq(WebhookDelivery::getWebhookId, id)
                .set(WebhookDelivery::getStatus, WebhookDelivery.PENDING).set(WebhookDelivery::getAttempts, 0)
                .set(WebhookDelivery::getError, null).set(WebhookDelivery::getHttpStatus, null)
                .set(WebhookDelivery::getDurationMs, null).set(WebhookDelivery::getFinishedAt, null)
                .set(WebhookDelivery::getNextAttemptAt, now).set(WebhookDelivery::getExpiresAt, now.plus(RESEND_TTL));
    }

    private static LambdaUpdateWrapper<WebhookDelivery> pending(long id) {
        return new LambdaUpdateWrapper<WebhookDelivery>().eq(WebhookDelivery::getWebhookId, id)
                .eq(WebhookDelivery::getStatus, WebhookDelivery.PENDING);
    }

    /** 积压改为立即到期，并至少再给几次机会；正在发送的（租约内）不动。 */
    private void wake(long id) {
        OffsetDateTime now = now();
        deliveries.update(null, pending(id)
                .and(q -> q.isNull(WebhookDelivery::getLastAttemptAt)
                        .or().le(WebhookDelivery::getLastAttemptAt, now.minus(WebhookDispatcher.LEASE)))
                .set(WebhookDelivery::getNextAttemptAt, now)
                .setSql("attempts = least(attempts, " + WebhookDispatcher.ATTEMPTS_AFTER_RECOVERY + ")"));
    }

    private Fields fields(SaveRequest r, boolean scopeRequired) {
        if (r == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "bodyEmpty");
        }
        String name = r.name() == null ? "" : r.name().strip();
        int length = name.codePointCount(0, name.length());
        if (length < 1 || length > MAX_NAME || CONTROL.matcher(name).find()) {
            throw ApiException.badRequest("INVALID_REQUEST", "pushName", MAX_NAME).with("path", "name");
        }
        boolean alarm = Boolean.TRUE.equals(r.onAlarm());
        boolean handling = Boolean.TRUE.equals(r.onHandling());
        boolean presence = Boolean.TRUE.equals(r.onPresence());
        if (!alarm && !handling && !presence) {
            throw ApiException.badRequest("INVALID_REQUEST", "pushContent").with("path", "onAlarm");
        }
        List<String> severities = r.severities() == null ? List.of() : r.severities().stream().distinct().toList();
        if (severities.stream().anyMatch(s -> s == null || !SEVERITIES.contains(s))) {
            throw ApiException.badRequest("INVALID_REQUEST", "pushSeverity").with("path", "severities");
        }
        ScopeRequest scope = r.scope();
        Long project = null;
        Long site = null;
        if (scope == null || (scope.type() == null && scope.projectCode() == null && scope.siteCode() == null)) {
            if (scopeRequired) {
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
        return new Fields(name, uri(r.url()), alarm, handling, presence, severities, project, site);
    }

    /** 地址格式校验与预检（连接时还会再查一次）。 */
    private URI uri(String raw) {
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
    private static String authorization(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String v = raw.strip();
        if (v.isEmpty() || v.length() > MAX_AUTHORIZATION || !HEADER_VALUE.matcher(v).matches()) {
            throw ApiException.badRequest("INVALID_REQUEST", "pushAuthorization", MAX_AUTHORIZATION).with("path", "authorization");
        }
        return v;
    }

    private static int port(URI u) {
        return u.getPort() >= 0 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    private Webhook require(long id) {
        Webhook w = webhooks.selectById(id);
        if (w == null) {
            throw ApiException.notFound("NOT_FOUND");
        }
        return w;
    }

    private Webhook requireEnabled(long id) {
        Webhook w = require(id);
        if (!w.getEnabled()) {
            throw ApiException.conflict("WEBHOOK_DISABLED");
        }
        return w;
    }

    private WebhookDelivery requireDelivery(long id, long deliveryId) {
        WebhookDelivery d = deliveries.selectById(deliveryId);
        if (d == null || d.getWebhookId() != id) {
            throw ApiException.notFound("NOT_FOUND");
        }
        return d;
    }

    private static ApiException versionConflict(Webhook w) {
        return ApiException.conflict("WEBHOOK_VERSION_CONFLICT", null, w.getUpdatedByName()).with("version", w.getVersion())
                .with("updatedByName", w.getUpdatedByName());
    }

    private WebhookView view(Webhook w) {
        ScopeView scope = new ScopeView("TENANT", null, null);
        if (w.getScopeSiteId() != null) {
            Site s = AuthorizationContext.unscoped(() -> sites.selectById(w.getScopeSiteId()));
            scope = new ScopeView("SITE", s == null ? null : s.getCode(), s == null ? null : s.getName());
        } else if (w.getScopeProjectId() != null) {
            Project p = AuthorizationContext.unscoped(() -> projects.selectById(w.getScopeProjectId()));
            scope = new ScopeView("PROJECT", p == null ? null : p.getCode(), p == null ? null : p.getName());
        }
        String health = !w.getEnabled() ? "DISABLED" : w.getProbeAt() != null ? "ABNORMAL"
                : w.getLastResultAt() == null ? "UNUSED" : w.getLastError() != null ? "FAILING" : "NORMAL";
        return new WebhookView(w.getId(), w.getName(), w.getUrl(), w.getOnAlarm(), w.getOnHandling(), w.getOnPresence(),
                w.getSeverities() == null ? List.of() : w.getSeverities(), scope, w.getEnabled(),
                w.getAuthorizationEnc() != null, health, w.getLastError(), w.getLastHttpStatus(), w.getLastResultAt(),
                w.getProbeAt(), count(w.getId(), WebhookDelivery.PENDING), count(w.getId(), WebhookDelivery.FAILED),
                w.getVersion(), w.getCreatedByName(), w.getUpdatedByName(), w.getCreatedAt(), w.getUpdatedAt());
    }

    private long count(long id, String status) {
        return deliveries.selectCount(new LambdaQueryWrapper<WebhookDelivery>().eq(WebhookDelivery::getWebhookId, id)
                .eq(WebhookDelivery::getStatus, status).ne(WebhookDelivery::getEvent, WebhookPayloads.TEST));
    }

    private Map<Long, String> deviceKeys(List<WebhookDelivery> rows) {
        List<Long> ids = rows.stream().map(WebhookDelivery::getDeviceId).filter(Objects::nonNull).distinct().toList();
        return ids.isEmpty() ? Map.of() : AuthorizationContext.unscoped(() -> devices.selectBatchIds(ids)).stream()
                .collect(Collectors.toMap(Device::getId, Device::getDeviceKey));
    }

    private static DeliveryView view(WebhookDelivery d, Map<Long, String> keys) {
        return new DeliveryView(d.getId(), d.getUid(), d.getEvent(), d.getDeviceId() == null ? null : keys.get(d.getDeviceId()),
                d.getOccurredAt(), d.getStatus(), d.getAttempts(),
                WebhookDelivery.PENDING.equals(d.getStatus()) ? d.getNextAttemptAt() : null, d.getError(), d.getHttpStatus(),
                d.getDurationMs(), d.getCreatedAt(), d.getFinishedAt());
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private static void audit(String action, long id, String name, URI uri, AuthPrincipal actor) {
        log.info("Webhook {}: id={} name={} host={} operator={}", action, id, name, uri.getHost(), actor.username());
    }
}
