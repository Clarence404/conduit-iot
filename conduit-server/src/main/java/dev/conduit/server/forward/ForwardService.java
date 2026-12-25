package dev.conduit.server.forward;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.forward.DataForward.Type;
import dev.conduit.server.forward.ForwardBatchMapper.Totals;
import dev.conduit.server.forward.ForwardDtos.BatchDetail;
import dev.conduit.server.forward.ForwardDtos.BatchView;
import dev.conduit.server.forward.ForwardDtos.ForwardView;
import dev.conduit.server.forward.ForwardDtos.HourView;
import dev.conduit.server.forward.ForwardDtos.ResendResult;
import dev.conduit.server.forward.ForwardDtos.SaveRequest;
import dev.conduit.server.forward.ForwardDtos.SecretView;
import dev.conduit.server.forward.sender.ForwardSender.Batch;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.thingmodel.ProductProperty;
import dev.conduit.server.thingmodel.ProductPropertyMapper;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import dev.conduit.server.webhook.PushTargets;
import dev.conduit.server.webhook.WebhookCrypto;
import dev.conduit.server.webhook.WebhookCrypto.UnreadableException;
import dev.conduit.server.webhook.WebhookCrypto.Use;
import dev.conduit.server.webhook.WebhookDtos.TestResult;
import dev.conduit.server.webhook.WebhookHttpClient;
import dev.conduit.server.webhook.WebhookHttpClient.BlockedAddressException;
import dev.conduit.server.webhook.WebhookHttpClient.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 数据转发的管理（V0.7-B 第二批 spec 第 3、7、8 节）。权限在网关与路径矩阵判断（租户级 push.manage），这里只处理当前租户。
 * 凭据只写不读；日志只记 id、名称、方式与操作人，不记完整地址与数据。
 */
@Service
public class ForwardService {

    private static final Logger log = LoggerFactory.getLogger(ForwardService.class);

    static final int MAX_PER_TENANT = 5;
    static final int MAX_SERVERS = 10;
    static final int MAX_PROPERTIES = 100;
    static final int MAX_CREDENTIAL = 256;
    private static final int DELETE_BATCH = 5000;
    static final Duration SECRET_OVERLAP = Duration.ofHours(24);
    static final Duration TEST_INTERVAL = Duration.ofSeconds(5);
    /** 重新发送后的有效期（同新数据）。 */
    static final Duration RESEND_TTL = Duration.ofHours(72);
    private static final Duration STATS = Duration.ofDays(30);
    private static final Set<String> MECHANISMS = Set.of("PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512");
    private static final Set<String> STATUSES = Set.of(ForwardBatch.PENDING, ForwardBatch.SENT, ForwardBatch.FAILED,
            ForwardBatch.ABANDONED);
    /** 主机名、IPv4 或带方括号的 IPv6，加端口。 */
    private static final Pattern SERVER = Pattern.compile("([A-Za-z0-9._-]{1,253}|\\[[0-9A-Fa-f:.]{2,45}]):([0-9]{1,5})");
    private static final Pattern KAFKA_TOPIC = Pattern.compile("[A-Za-z0-9._-]{1,249}");

    private final DataForwardMapper forwards;
    private final ForwardBatchMapper batches;
    private final PushTargets targets;
    private final ProductMapper products;
    private final ProductPropertyMapper properties;
    private final TenantMapper tenants;
    private final WebhookCrypto crypto;
    private final WebhookHttpClient network;
    private final ForwardDispatcher dispatcher;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ForwardService(DataForwardMapper forwards, ForwardBatchMapper batches, PushTargets targets, ProductMapper products,
                          ProductPropertyMapper properties, TenantMapper tenants, WebhookCrypto crypto,
                          WebhookHttpClient network, ForwardDispatcher dispatcher, ObjectMapper json, TransactionTemplate tx,
                          Clock clock) {
        this.forwards = forwards;
        this.batches = batches;
        this.targets = targets;
        this.products = products;
        this.properties = properties;
        this.tenants = tenants;
        this.crypto = crypto;
        this.network = network;
        this.dispatcher = dispatcher;
        this.json = json;
        this.tx = tx;
        this.clock = clock;
    }

    /** 本租户全部转发（最多 5 个，不分页），按名称排序。 */
    public List<ForwardView> list() {
        return forwards.selectList(new LambdaQueryWrapper<DataForward>().orderByAsc(DataForward::getName)).stream()
                .map(this::view).toList();
    }

    /** 详情；不存在 404。 */
    public ForwardView get(long id) {
        return view(require(id));
    }

    /** 新建（缺省启用），返回视图；HTTP 另返回只出现一次的签名密钥。 */
    public SecretView create(AuthPrincipal actor, SaveRequest r) {
        DataForward f = fields(r, null);
        long tenant = TenantContext.require();
        String secret = f.getType() == Type.HTTP ? crypto.newSecret() : null;
        f.setTenantId(tenant);
        f.setSecretEnc(secret == null ? null : crypto.encrypt(tenant, Use.SECRET, secret));
        f.setAuthorizationEnc(seal(tenant, Use.AUTHORIZATION, r.authorization(), null));
        f.setPasswordEnc(seal(tenant, Use.PASSWORD, r.password(), null));
        f.setCreatedByName(actor.username());
        f.setUpdatedByName(actor.username());
        try {
            tx.executeWithoutResult(status -> {
                tenants.lockById(tenant);
                if (forwards.selectCount(null) >= MAX_PER_TENANT) {
                    throw ApiException.conflict("TOO_MANY_FORWARDS", null, MAX_PER_TENANT);
                }
                forwards.insert(f);
            });
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("FORWARD_NAME_EXISTS");
        }
        audit("created", f, actor);
        return new SecretView(get(f.getId()), secret);
    }

    /**
     * 修改（整体替换，方式不可改）。换了目标或关掉加密而库里存有凭据时，必须同时重新填写或清除：否则能改转发的人可以把别人填的
     * 凭据发到自己的服务器上读出来。改动后清除异常状态，积压立即重试。
     */
    public ForwardView update(AuthPrincipal actor, long id, SaveRequest r) {
        DataForward old = require(id);
        DataForward f = fields(r, old);
        if (r.expectedVersion() == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "expectedVersionRequired").with("path", "expectedVersion");
        }
        if (!r.expectedVersion().equals(old.getVersion())) {
            throw versionConflict(old);
        }
        if (!sameTarget(old, f)) {
            if (old.getAuthorizationEnc() != null && r.authorization() == null) {
                throw ApiException.badRequest("FORWARD_CREDENTIAL_REQUIRED").with("path", "authorization");
            }
            if (old.getPasswordEnc() != null && r.password() == null) {
                throw ApiException.badRequest("FORWARD_CREDENTIAL_REQUIRED").with("path", "password");
            }
        }
        int n;
        try {
            n = forwards.update(null, new LambdaUpdateWrapper<DataForward>().eq(DataForward::getId, id)
                    .eq(DataForward::getVersion, r.expectedVersion())
                    .set(DataForward::getName, f.getName()).set(DataForward::getUrl, f.getUrl())
                    .set(DataForward::getServers, f.getServers()).set(DataForward::getTopic, f.getTopic())
                    .set(DataForward::getTls, f.getTls()).set(DataForward::getMechanism, f.getMechanism())
                    .set(DataForward::getUsername, f.getUsername())
                    .set(DataForward::getAuthorizationEnc, seal(old.getTenantId(), Use.AUTHORIZATION, r.authorization(),
                            old.getAuthorizationEnc()))
                    .set(DataForward::getPasswordEnc, f.getUsername() == null ? null
                            : seal(old.getTenantId(), Use.PASSWORD, r.password(), old.getPasswordEnc()))
                    .set(DataForward::getProductId, f.getProductId())
                    .set(DataForward::getProperties, f.getProperties(), "typeHandler=dev.conduit.server.alarm.StringListArrayTypeHandler")
                    .set(DataForward::getScopeProjectId, f.getScopeProjectId()).set(DataForward::getScopeSiteId, f.getScopeSiteId())
                    .set(DataForward::getUpdatedByName, actor.username())
                    .setSql("version = version + 1, updated_at = now(), consecutive_failures = 0, probe_at = null"));
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("FORWARD_NAME_EXISTS");
        }
        if (n == 0) {
            throw versionConflict(require(id));
        }
        wake(id);
        DataForward now = require(id);
        audit("updated", now, actor);
        return view(now);
    }

    /** 删除转发、积压与全部记录：先停用使存档不再写入，再分批删记录，最后删转发。 */
    public void delete(AuthPrincipal actor, long id) {
        DataForward f = require(id);
        forwards.update(null, new LambdaUpdateWrapper<DataForward>().eq(DataForward::getId, id).set(DataForward::getEnabled, false));
        while (batches.deleteBatch(id, DELETE_BATCH) == DELETE_BATCH) {
            // 继续删下一批
        }
        forwards.deleteById(id);
        audit("deleted", f, actor);
    }

    /** 启用（停用期间的数据不补）或停用（清空积压，记为已放弃）；状态没变时不动。 */
    public ForwardView toggle(AuthPrincipal actor, long id, boolean enabled) {
        DataForward f = require(id);
        if (f.getEnabled() != enabled) {
            tx.executeWithoutResult(status -> {
                forwards.update(null, new LambdaUpdateWrapper<DataForward>().eq(DataForward::getId, id)
                        .set(DataForward::getEnabled, enabled).set(DataForward::getUpdatedByName, actor.username())
                        .setSql("version = version + 1, updated_at = now(), consecutive_failures = 0, probe_at = null"));
                if (!enabled) {
                    batches.update(null, pending(id).set(ForwardBatch::getStatus, ForwardBatch.ABANDONED)
                            .set(ForwardBatch::getBody, null).set(ForwardBatch::getError, "DISABLED")
                            .set(ForwardBatch::getFinishedAt, now()));
                }
            });
            audit(enabled ? "enabled" : "disabled", f, actor);
        }
        return get(id);
    }

    /** 重新生成签名密钥：旧密钥 24 小时内继续一起签名（解不开的旧密钥直接作废）；同时结束异常、重试积压。 */
    public SecretView rotateSecret(AuthPrincipal actor, long id) {
        DataForward f = require(id);
        if (f.getType() != Type.HTTP) {
            throw ApiException.conflict("FORWARD_NO_SECRET");
        }
        String secret = crypto.newSecret();
        boolean readable;
        try {
            crypto.decrypt(f.getTenantId(), Use.SECRET, f.getSecretEnc());
            readable = true;
        } catch (UnreadableException e) {
            readable = false;
        }
        forwards.update(null, new LambdaUpdateWrapper<DataForward>().eq(DataForward::getId, id)
                .set(DataForward::getSecretEnc, crypto.encrypt(f.getTenantId(), Use.SECRET, secret))
                .set(DataForward::getPrevSecretEnc, readable ? f.getSecretEnc() : null)
                .set(DataForward::getPrevSecretUntil, readable ? now().plus(SECRET_OVERLAP) : null)
                .set(DataForward::getUpdatedByName, actor.username())
                .setSql("version = version + 1, updated_at = now(), consecutive_failures = 0, probe_at = null"));
        wake(id);
        audit("secret rotated", f, actor);
        return new SecretView(get(id), secret);
    }

    /** 当场发一条带 {@code "test": true} 的测试数据；成功时结束异常、放行积压，失败不影响状态。每个转发 5 秒一次，不进转发记录。 */
    public TestResult test(AuthPrincipal actor, long id) {
        DataForward f = require(id);
        OffsetDateTime now = now();
        if (forwards.update(null, new LambdaUpdateWrapper<DataForward>().eq(DataForward::getId, id)
                .and(q -> q.isNull(DataForward::getLastTestAt).or().le(DataForward::getLastTestAt, now.minus(TEST_INTERVAL)))
                .set(DataForward::getLastTestAt, now)) == 0) {
            throw ApiException.of(HttpStatus.TOO_MANY_REQUESTS, "WEBHOOK_TEST_TOO_FREQUENT");
        }
        Result r;
        try {
            String record = json.writeValueAsString(new java.util.LinkedHashMap<>(Map.of("test", true, "deviceKey", "test",
                    "deviceName", "Test device", "productKey", "test", "ts", now.toInstant().toEpochMilli(),
                    "values", Map.of("value", 1))));
            r = dispatcher.post(f, dispatcher.credentials(f), new Batch(UUID.randomUUID().toString(), "test",
                    tenants.selectById(f.getTenantId()).getCode(), List.of(record)));
        } catch (UnreadableException e) {
            throw ApiException.conflict("FORWARD_CREDENTIAL_UNREADABLE");
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        if (r.ok()) {
            OffsetDateTime done = now();
            forwards.update(null, new LambdaUpdateWrapper<DataForward>().eq(DataForward::getId, id)
                    .setSql("consecutive_failures = 0, probe_at = null, last_error = null")
                    .set(DataForward::getLastSuccessAt, done).set(DataForward::getLastResultAt, done)
                    .set(DataForward::getLastHttpStatus, r.httpStatus()));
            if (f.getProbeAt() != null) {
                wake(id);
            }
        }
        audit("tested", f, actor);
        return new TestResult(r.ok(), r.httpStatus(), r.error(), r.durationMs());
    }

    /** 近 30 天每小时的条数，没有数据的小时不出现。 */
    public List<HourView> stats(long id) {
        require(id);
        return batches.hours(id, now().minus(STATS)).stream()
                .map(h -> new HourView(h.hour(), h.sent(), h.failed())).toList();
    }

    /** 转发记录，新的在前；不含数据。 */
    public PageView<BatchView> batches(long id, String status, int page, int size) {
        require(id);
        if (status != null && !STATUSES.contains(status)) {
            throw ApiException.badRequest("INVALID_REQUEST", "pushStatus").with("path", "status");
        }
        IPage<ForwardBatch> rows = batches.selectPage(new Page<>(page, size), new LambdaQueryWrapper<ForwardBatch>()
                .select(ForwardBatch.class, c -> !c.getColumn().equals("body"))
                .eq(ForwardBatch::getForwardId, id).eq(status != null, ForwardBatch::getStatus, status)
                .orderByDesc(ForwardBatch::getId));
        Set<Long> available = available(rows.getRecords());
        return new PageView<>(rows.getRecords().stream().map(b -> view(b, available.contains(b.getId()))).toList(),
                rows.getTotal(), page, size);
    }

    /** 单批记录与数据（JSON 数组）；数据已清理时为 null。 */
    public BatchDetail batch(long id, long batchId) {
        ForwardBatch b = requireBatch(id, batchId);
        return new BatchDetail(view(b, b.getBody() != null),
                b.getBody() == null ? null : "[" + String.join(",", ForwardBody.unpack(b.getBody())) + "]");
    }

    /** 重新发送一批失败的：编号与数据不变，次数重新计；数据已清理的不能重发。 */
    public BatchView resend(AuthPrincipal actor, long id, long batchId) {
        DataForward f = requireEnabled(id);
        requireBatch(id, batchId);
        if (batches.update(null, again(id).eq(ForwardBatch::getId, batchId)) == 0) {
            throw ApiException.conflict("FORWARD_BATCH_STATE");
        }
        audit("resend 1", f, actor);
        return batch(id, batchId).batch();
    }

    /** 重新发送全部失败且数据还在的。 */
    public ResendResult resendFailed(AuthPrincipal actor, long id) {
        DataForward f = requireEnabled(id);
        int n = batches.update(null, again(id));
        audit("resend " + n, f, actor);
        return new ResendResult(n);
    }

    private LambdaUpdateWrapper<ForwardBatch> again(long id) {
        OffsetDateTime now = now();
        return new LambdaUpdateWrapper<ForwardBatch>().eq(ForwardBatch::getForwardId, id)
                .eq(ForwardBatch::getStatus, ForwardBatch.FAILED).isNotNull(ForwardBatch::getBody)
                .set(ForwardBatch::getStatus, ForwardBatch.PENDING).set(ForwardBatch::getAttempts, 0)
                .set(ForwardBatch::getError, null).set(ForwardBatch::getHttpStatus, null)
                .set(ForwardBatch::getDurationMs, null).set(ForwardBatch::getFinishedAt, null)
                .set(ForwardBatch::getNextAttemptAt, now).set(ForwardBatch::getExpiresAt, now.plus(RESEND_TTL));
    }

    private static LambdaUpdateWrapper<ForwardBatch> pending(long id) {
        return new LambdaUpdateWrapper<ForwardBatch>().eq(ForwardBatch::getForwardId, id)
                .eq(ForwardBatch::getStatus, ForwardBatch.PENDING);
    }

    /** 等着重试的改为立即到期，并至少再给几次机会；没试过的本就到期，正在发送的（租约内）不动。 */
    private void wake(long id) {
        OffsetDateTime now = now();
        batches.update(null, pending(id).le(ForwardBatch::getLastAttemptAt, now.minus(ForwardDispatcher.LEASE))
                .set(ForwardBatch::getNextAttemptAt, now)
                .setSql("attempts = least(attempts, " + ForwardDispatcher.ATTEMPTS_AFTER_RECOVERY + ")"));
    }

    /** 校验并填入除凭据外的字段；{@code old} 非空为修改。 */
    private DataForward fields(SaveRequest r, DataForward old) {
        if (r == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "bodyEmpty");
        }
        DataForward f = new DataForward();
        f.setName(PushTargets.name(r.name()));
        Type type = java.util.Arrays.stream(Type.values()).filter(t -> t.name().equals(r.type())).findFirst()
                .orElseThrow(() -> ApiException.badRequest("INVALID_REQUEST", "forwardType").with("path", "type"));
        if (old != null && old.getType() != type) {
            throw ApiException.badRequest("INVALID_REQUEST", "forwardTypeFixed").with("path", "type");
        }
        f.setType(type);
        rejectForeign(type, r);
        if (type == Type.HTTP) {
            f.setUrl(targets.uri(r.url()).toString());
            f.setTls(f.getUrl().regionMatches(true, 0, "https:", 0, 6));
            PushTargets.authorization(r.authorization());
        } else {
            f.setTls(!Boolean.FALSE.equals(r.tls()));
            f.setServers(servers(type, r.servers(), f.getTls()));
            f.setTopic(topic(type, r.topic()));
            f.setUsername(credential(r.username(), "username"));
            credential(r.password(), "password");
            if (f.getUsername() == null && r.password() != null && !r.password().isEmpty()) {
                throw ApiException.badRequest("INVALID_REQUEST", "forwardUsername").with("path", "username");
            }
            if (type == Type.KAFKA && f.getUsername() != null) {
                if (r.mechanism() == null || !MECHANISMS.contains(r.mechanism())) {
                    throw ApiException.badRequest("INVALID_REQUEST", "forwardMechanism").with("path", "mechanism");
                }
                f.setMechanism(r.mechanism());
            }
        }
        product(r, f);
        PushTargets.Scope scope = targets.scope(r.scope(), old != null);
        f.setScopeProjectId(scope.projectId());
        f.setScopeSiteId(scope.siteId());
        return f;
    }

    /** 填了别的方式的字段说明请求写错了，不悄悄忽略。 */
    private static void rejectForeign(Type type, SaveRequest r) {
        Map<String, Object> foreign = new java.util.LinkedHashMap<>();
        if (type == Type.HTTP) {
            foreign.put("servers", r.servers());
            foreign.put("topic", r.topic());
            foreign.put("tls", r.tls());
            foreign.put("username", r.username());
            foreign.put("password", r.password());
        } else {
            foreign.put("url", r.url());
            foreign.put("authorization", r.authorization());
        }
        if (type != Type.KAFKA) {
            foreign.put("mechanism", r.mechanism());
        }
        foreign.forEach((k, v) -> {
            if (v != null) {
                throw ApiException.badRequest("INVALID_REQUEST", "forwardForeignField", k, type.name()).with("path", k);
            }
        });
    }

    private String servers(Type type, String raw, boolean tls) {
        List<String> all = raw == null ? List.of() : java.util.Arrays.stream(raw.split(",")).map(String::strip)
                .filter(s -> !s.isEmpty()).toList();
        int max = type == Type.KAFKA ? MAX_SERVERS : 1;
        if (all.isEmpty() || all.size() > max) {
            throw ApiException.badRequest("INVALID_REQUEST", "forwardServers", max).with("path", "servers");
        }
        for (String s : all) {
            Matcher m = SERVER.matcher(s);
            if (!m.matches() || Integer.parseInt(m.group(2)) < 1 || Integer.parseInt(m.group(2)) > 65535) {
                throw ApiException.badRequest("INVALID_REQUEST", "forwardServers", max).with("path", "servers");
            }
            String host = m.group(1).startsWith("[") ? m.group(1).substring(1, m.group(1).length() - 1) : m.group(1);
            try {
                network.resolvePermitted(host, !tls);
            } catch (BlockedAddressException e) {
                throw ApiException.badRequest("FORWARD_SERVER_BLOCKED").with("path", "servers");
            } catch (UnknownHostException e) {
                throw ApiException.badRequest("WEBHOOK_URL_UNRESOLVED").with("path", "servers");
            }
        }
        String joined = String.join(",", all);
        if (joined.length() > 1024) {
            throw ApiException.badRequest("INVALID_REQUEST", "forwardServers", max).with("path", "servers");
        }
        return joined;
    }

    private static String topic(Type type, String raw) {
        String t = raw == null ? "" : raw.strip();
        boolean ok = type == Type.KAFKA ? KAFKA_TOPIC.matcher(t).matches() && !t.equals(".") && !t.equals("..")
                : !t.isEmpty() && t.length() <= 256 && !t.startsWith("$") && !t.contains("#") && !t.contains("+")
                        && !PushTargets.hasControl(t);
        if (!ok) {
            throw ApiException.badRequest("INVALID_REQUEST", type == Type.KAFKA ? "forwardKafkaTopic" : "forwardMqttTopic")
                    .with("path", "topic");
        }
        return t;
    }

    /** 账号与密码：空为没有，不含控制字符。 */
    private static String credential(String v, String path) {
        if (v == null || v.isEmpty()) {
            return null;
        }
        if (v.length() > MAX_CREDENTIAL || PushTargets.hasControl(v)) {
            throw ApiException.badRequest("INVALID_REQUEST", "forwardCredential", MAX_CREDENTIAL).with("path", path);
        }
        return v;
    }

    private void product(SaveRequest r, DataForward f) {
        List<String> wanted = r.properties() == null ? List.of() : r.properties().stream().filter(Objects::nonNull).distinct().toList();
        f.setProperties(wanted);
        if (r.productKey() == null || r.productKey().isEmpty()) {
            if (!wanted.isEmpty()) {
                throw ApiException.badRequest("INVALID_REQUEST", "forwardProduct").with("path", "properties");
            }
            return;
        }
        // 权限是租户级的，不再按范围过滤
        Product p = AuthorizationContext.unscoped(() -> products.selectOne(new LambdaQueryWrapper<Product>()
                .eq(Product::getProductKey, r.productKey())));
        if (p == null) {
            throw ApiException.notFound("PRODUCT_NOT_FOUND");
        }
        f.setProductId(p.getId());
        if (wanted.size() > MAX_PROPERTIES) {
            throw ApiException.badRequest("INVALID_REQUEST", "forwardProperties", MAX_PROPERTIES).with("path", "properties");
        }
        if (!wanted.isEmpty()) {
            Set<String> known = AuthorizationContext.unscoped(() -> properties.selectList(new LambdaQueryWrapper<ProductProperty>()
                    .eq(ProductProperty::getProductId, p.getId()))).stream().map(ProductProperty::getIdentifier)
                    .collect(Collectors.toSet());
            List<String> missing = new ArrayList<>(wanted);
            missing.removeAll(known);
            if (!missing.isEmpty()) {
                throw ApiException.badRequest("FORWARD_PROPERTY_UNKNOWN", null, missing).with("path", "properties");
            }
        }
    }

    /** null = 保持原值，空串 = 清除，其余加密。 */
    private String seal(long tenant, Use use, String raw, String old) {
        return raw == null ? old : raw.isBlank() ? null : crypto.encrypt(tenant, use, use == Use.AUTHORIZATION ? raw.strip() : raw);
    }

    private static boolean sameTarget(DataForward a, DataForward b) {
        if (a.getType() != Type.HTTP) {
            return a.getServers().equalsIgnoreCase(b.getServers()) && (b.getTls() || !a.getTls());
        }
        URI x = URI.create(a.getUrl());
        URI y = URI.create(b.getUrl());
        return x.getScheme().equalsIgnoreCase(y.getScheme()) && x.getHost().equalsIgnoreCase(y.getHost())
                && port(x) == port(y);
    }

    private static int port(URI u) {
        return u.getPort() >= 0 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    private DataForward require(long id) {
        DataForward f = forwards.selectById(id);
        if (f == null) {
            throw ApiException.notFound("NOT_FOUND");
        }
        return f;
    }

    private DataForward requireEnabled(long id) {
        DataForward f = require(id);
        if (!f.getEnabled()) {
            throw ApiException.conflict("FORWARD_DISABLED");
        }
        return f;
    }

    private ForwardBatch requireBatch(long id, long batchId) {
        ForwardBatch b = batches.selectById(batchId);
        if (b == null || b.getForwardId() != id) {
            throw ApiException.notFound("NOT_FOUND");
        }
        return b;
    }

    private static ApiException versionConflict(DataForward f) {
        return ApiException.conflict("FORWARD_VERSION_CONFLICT", null, f.getUpdatedByName()).with("version", f.getVersion())
                .with("updatedByName", f.getUpdatedByName());
    }

    /** 数据还在的批次。 */
    private Set<Long> available(List<ForwardBatch> rows) {
        List<Long> ids = rows.stream().map(ForwardBatch::getId).toList();
        return ids.isEmpty() ? Set.of() : batches.selectList(new LambdaQueryWrapper<ForwardBatch>().select(ForwardBatch::getId)
                .in(ForwardBatch::getId, ids).isNotNull(ForwardBatch::getBody)).stream().map(ForwardBatch::getId)
                .collect(Collectors.toSet());
    }

    private ForwardView view(DataForward f) {
        Product p = f.getProductId() == null ? null
                : AuthorizationContext.unscoped(() -> products.selectById(f.getProductId()));
        Totals t = batches.totals(f.getId(), now().minusHours(24));
        String health = !f.getEnabled() ? "DISABLED" : f.getProbeAt() != null ? "ABNORMAL"
                : f.getLastResultAt() == null ? "UNUSED" : f.getLastError() != null ? "FAILING" : "NORMAL";
        return new ForwardView(f.getId(), f.getName(), f.getType().name(), f.getUrl(), f.getAuthorizationEnc() != null,
                f.getServers(), f.getTopic(), f.getType() == Type.HTTP ? null : f.getTls(), f.getMechanism(), f.getUsername(),
                f.getPasswordEnc() != null, p == null ? null : p.getProductKey(), p == null ? null : p.getName(),
                f.getProperties() == null ? List.of() : f.getProperties(),
                targets.scopeView(f.getScopeProjectId(), f.getScopeSiteId()), f.getEnabled(), health, f.getLastError(),
                f.getLastHttpStatus(), f.getLastResultAt(), f.getProbeAt(), t.pending(), t.oldestPendingAt(), t.sent(),
                t.failed(), f.getVersion(), f.getCreatedByName(), f.getUpdatedByName(), f.getCreatedAt(), f.getUpdatedAt());
    }

    private static BatchView view(ForwardBatch b, boolean available) {
        return new BatchView(b.getId(), b.getUid(), b.getRecords(), b.getFirstTs(), b.getLastTs(), b.getStatus(), available,
                b.getAttempts(), ForwardBatch.PENDING.equals(b.getStatus()) ? b.getNextAttemptAt() : null, b.getError(),
                b.getHttpStatus(), b.getDurationMs(), b.getCreatedAt(), b.getFinishedAt());
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private static void audit(String action, DataForward f, AuthPrincipal actor) {
        log.info("Data forward {}: id={} name={} type={} operator={}", action, f.getId(), f.getName(), f.getType(), actor.username());
    }
}
