package dev.conduit.server.apikey;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.apikey.ApiCallDtos.CallView;
import dev.conduit.server.apikey.ApiKeyDtos.CreateRequest;
import dev.conduit.server.apikey.ApiKeyDtos.CreatedView;
import dev.conduit.server.apikey.ApiKeyDtos.KeyPage;
import dev.conduit.server.apikey.ApiKeyDtos.KeyView;
import dev.conduit.server.apikey.ApiKeyDtos.UserRef;
import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AppUserMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * API 密钥的创建、列表、吊销与调用记录查询（V0.7-A spec 第 8 节、9.1、9.2）。
 * <p>创建永远是本人：平台管理员与代入身份 403 {@code API_KEY_NOT_ALLOWED}（代入是临时的支持操作，不应留下长期凭据）。
 * 上限（每用户 10 把、每租户 200 把未吊销，含已过期未吊销）与本人未吊销密钥中名称唯一，在锁住租户行后计数判断，
 * 并发创建串行化。完整密钥文本只在创建响应中出现一次，库中只存 keyId 与 secret 的 SHA-256。
 * <p>所有查询经受租户过滤的 MyBatis Mapper；{@code app_user} 不受租户过滤，查用户时显式带当前租户。
 * 日志只记 keyId、名称、访问级别与操作人，从不记 token、secret 或哈希。
 */
@Service
public class ApiKeyService {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyService.class);

    /** 每个用户最多的未吊销密钥数（含已过期未吊销）。 */
    static final int MAX_PER_USER = 10;
    /** 每个租户最多的未吊销密钥数。 */
    static final int MAX_PER_TENANT = 200;
    /** 名称最大码点数。 */
    static final int MAX_NAME = 64;
    /** 可选的有效天数。 */
    static final Set<Integer> EXPIRES_DAYS = Set.of(30, 90, 365, 730);
    /** 省略 expiresInDays 时的有效天数。 */
    static final int DEFAULT_EXPIRES_DAYS = 365;
    /** keyId 撞唯一约束时的最多尝试次数。 */
    private static final int MAX_ATTEMPTS = 3;
    private static final String ACTIVE = "ACTIVE";
    private static final String REVOKED = "REVOKED";

    private final ApiKeyMapper keys;
    private final ApiCallLogMapper callLogs;
    private final AppUserMapper users;
    private final ApiKeyProperties properties;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final TransactionTemplate nested;
    private final SecureRandom random = new SecureRandom();

    public ApiKeyService(ApiKeyMapper keys, ApiCallLogMapper callLogs, AppUserMapper users, ApiKeyProperties properties, ObjectMapper json,
                         PlatformTransactionManager transactionManager) {
        this.keys = keys;
        this.callLogs = callLogs;
        this.users = users;
        this.properties = properties;
        this.json = json;
        this.tx = new TransactionTemplate(transactionManager);
        this.nested = new TransactionTemplate(transactionManager);
        this.nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    // ------------------------------------------------------------------ 我的密钥

    /**
     * 为调用者本人创建密钥（201）。
     *
     * @param body 原始请求体（严格读取；用 {@code has("expiresInDays")} 区分省略与显式 null）
     * @throws ApiException 403 {@code API_KEY_NOT_ALLOWED}；400 {@code UNKNOWN_FIELD} / {@code INVALID_REQUEST}（带 {@code path}）；
     *                      409 {@code TOO_MANY_API_KEYS} / {@code API_KEY_NAME_EXISTS}
     */
    public CreatedView create(AuthPrincipal actor, JsonNode body) {
        requireTenantUser(actor);
        CreateRequest r = BatchRequestReader.read(json, body, CreateRequest.class);
        if (r == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "bodyEmpty").with("path", "body");
        }
        String name = name(r.name());
        ApiKeyAccess access = access(r.access());
        int max = properties.maxRateLimit();
        int rate = r.rateLimit() == null ? Math.min(properties.defaultRateLimit(), max) : r.rateLimit();
        if (rate < 1 || rate > max) {
            throw ApiException.badRequest("INVALID_REQUEST", "rateLimit", max).with("path", "rateLimit");
        }
        Integer days = body.has("expiresInDays") ? r.expiresInDays() : Integer.valueOf(DEFAULT_EXPIRES_DAYS);
        if (days != null && !EXPIRES_DAYS.contains(days)) {
            throw ApiException.badRequest("INVALID_REQUEST", "expiresInDays").with("path", "expiresInDays");
        }
        long tenant = TenantContext.require();

        ApiKey k = new ApiKey();
        k.setTenantId(tenant);
        k.setUserId(actor.userId());
        k.setName(name);
        k.setAccess(access);
        k.setRateLimit(rate);
        k.setStatus(ACTIVE);
        k.setExpiresAt(days == null ? null : Instant.now().plus(Duration.ofDays(days)));
        k.setCreatedByName(actor.username());
        ApiKeyTokens.Generated g = tx.execute(status -> {
            keys.lockTenant(tenant);
            if (keys.countActiveByUser(actor.userId()) >= MAX_PER_USER) {
                throw ApiException.conflict("TOO_MANY_API_KEYS", "perUser", MAX_PER_USER);
            }
            if (keys.countActive() >= MAX_PER_TENANT) {
                throw ApiException.conflict("TOO_MANY_API_KEYS", "perTenant", MAX_PER_TENANT);
            }
            if (keys.existsActiveName(actor.userId(), name)) {
                throw ApiException.conflict("API_KEY_NAME_EXISTS");
            }
            return insertWithRetry(k);
        });
        log.info("API key created: keyId={} name={} access={} operator={}", k.getKeyId(), k.getName(), access,
                actor.username());
        return new CreatedView(views(List.of(keys.selectById(k.getId()))).get(0), g.token());
    }

    /** 生成并插入；keyId 撞唯一约束时在保存点内重试（最多 3 次），其他冲突原样抛出。 */
    private ApiKeyTokens.Generated insertWithRetry(ApiKey k) {
        for (int attempt = 1; ; attempt++) {
            ApiKeyTokens.Generated g = ApiKeyTokens.generate(random);
            k.setKeyId(g.keyId());
            k.setSecretHash(g.secretHash());
            try {
                nested.executeWithoutResult(s -> keys.insert(k));
                return g;
            } catch (DuplicateKeyException e) {
                if (attempt >= MAX_ATTEMPTS || !String.valueOf(e.getMessage()).contains("key_id")) {
                    throw e;
                }
                k.setId(null);
            }
        }
    }

    /** 本人的全部密钥（含已吊销），按创建时间倒序。 */
    public KeyPage listMine(AuthPrincipal actor, int page, int size) {
        requireTenantUser(actor);
        return page(new LambdaQueryWrapper<ApiKey>().eq(ApiKey::getUserId, actor.userId()), page, size);
    }

    /**
     * 吊销本人的一把未吊销密钥。
     *
     * @throws ApiException 403 {@code API_KEY_NOT_ALLOWED}；404 不是本人的；409 {@code API_KEY_REVOKED}
     */
    public KeyView revokeMine(AuthPrincipal actor, long id) {
        return revoke(actor, requireMine(actor, id));
    }

    /** 本人的密钥；平台管理员与代入身份 403 {@code API_KEY_NOT_ALLOWED}，不存在、他租户或不是本人的 404。 */
    public ApiKey requireMine(AuthPrincipal actor, long id) {
        requireTenantUser(actor);
        ApiKey k = keys.selectById(id);
        if (k == null || k.getUserId() == null || k.getUserId() != actor.userId()) {
            throw ApiException.notFound("NOT_FOUND");
        }
        return k;
    }

    // ------------------------------------------------------------------ 本租户密钥

    /**
     * 本租户全部密钥。
     *
     * @param keyword  名称或 keyId 包含（{@code %}、{@code _}、{@code \} 按字面）
     * @param status   {@code ACTIVE} / {@code REVOKED}，其他 400 {@code INVALID_REQUEST}；过期由视图 {@code expired} 表示
     * @param username 所属用户名；本租户没有该用户时返回空页
     */
    public KeyPage listTenant(String keyword, String status, String username, int page, int size) {
        String st = status == null || status.isBlank() ? null : status.strip();
        if (st != null && !ACTIVE.equals(st) && !REVOKED.equals(st)) {
            throw ApiException.badRequest("INVALID_REQUEST", "apiKeyStatus").with("path", "status");
        }
        LambdaQueryWrapper<ApiKey> q = new LambdaQueryWrapper<ApiKey>().eq(st != null, ApiKey::getStatus, st);
        if (keyword != null && !keyword.isBlank()) {
            String k = likeLiteral(keyword.strip());
            q.and(w -> w.like(ApiKey::getName, k).or().like(ApiKey::getKeyId, k));
        }
        if (username != null && !username.isBlank()) {
            AppUser u = users.selectOne(new LambdaQueryWrapper<AppUser>()
                    .eq(AppUser::getTenantId, TenantContext.require()).eq(AppUser::getUsername, username.strip()));
            if (u == null) {
                return new KeyPage(List.of(), 0, page, size, properties.maxRateLimit());
            }
            q.eq(ApiKey::getUserId, u.getId());
        }
        return page(q, page, size);
    }

    /**
     * 吊销本租户任一把未吊销密钥（租户管理）。
     *
     * @throws ApiException 404 不存在或他租户；409 {@code API_KEY_REVOKED}
     */
    public KeyView revokeAny(AuthPrincipal actor, long id) {
        return revoke(actor, requireInTenant(id));
    }

    /** 本租户的密钥；不存在或他租户 404。 */
    public ApiKey requireInTenant(long id) {
        ApiKey k = keys.selectById(id);
        if (k == null) {
            throw ApiException.notFound("NOT_FOUND");
        }
        return k;
    }

    // ------------------------------------------------------------------ 调用记录

    /**
     * 一把密钥的调用记录，按调用时刻倒序。
     *
     * @param key         已经过归属校验的密钥（{@link #requireMine} / {@link #requireInTenant}）
     * @param statusClass {@code 2xx} / {@code 4xx} / {@code 5xx} 或空（不筛选），其他 400 {@code INVALID_REQUEST}
     */
    public PageView<CallView> calls(ApiKey key, String statusClass, int page, int size) {
        Integer from = statusFrom(statusClass);
        LambdaQueryWrapper<ApiCallLog> q = new LambdaQueryWrapper<ApiCallLog>().eq(ApiCallLog::getApiKeyId, key.getId());
        if (from != null) {
            q.ge(ApiCallLog::getStatus, from).lt(ApiCallLog::getStatus, from + 100);
        }
        q.orderByDesc(ApiCallLog::getCalledAt).orderByDesc(ApiCallLog::getId);
        IPage<ApiCallLog> result = callLogs.selectPage(new Page<>(page, size), q);
        List<CallView> items = result.getRecords().stream()
                .map(c -> new CallView(c.getId(), c.getMethod(), c.getPath(), c.getStatus(), c.getDurationMs(),
                        c.getClientIp(), c.getCalledAt()))
                .toList();
        return new PageView<>(items, result.getTotal(), page, size);
    }

    // ------------------------------------------------------------------ 内部

    /** 调用记录的状态筛选 {@code 2xx} / {@code 4xx} / {@code 5xx} → 起始状态码；空为 null，其他 400。 */
    static Integer statusFrom(String statusClass) {
        return statusClass == null || statusClass.isBlank() ? null : switch (statusClass) {
            case "2xx" -> 200;
            case "4xx" -> 400;
            case "5xx" -> 500;
            default -> throw ApiException.badRequest("INVALID_REQUEST", "callStatus").with("path", "status");
        };
    }

    /** 带条件的吊销：只改仍为 ACTIVE 的行，0 行即已吊销（409）。 */
    private KeyView revoke(AuthPrincipal actor, ApiKey k) {
        int changed = keys.update(null, new LambdaUpdateWrapper<ApiKey>()
                .set(ApiKey::getStatus, REVOKED)
                .set(ApiKey::getRevokedAt, Instant.now())
                .set(ApiKey::getRevokedByName, actor.username())
                .eq(ApiKey::getId, k.getId())
                .eq(ApiKey::getStatus, ACTIVE));
        if (changed == 0) {
            throw ApiException.conflict("API_KEY_REVOKED");
        }
        log.info("API key revoked: keyId={} name={} access={} operator={}", k.getKeyId(), k.getName(), k.getAccess(),
                actor.username());
        return views(List.of(keys.selectById(k.getId()))).get(0);
    }

    private KeyPage page(LambdaQueryWrapper<ApiKey> q, int page, int size) {
        q.orderByDesc(ApiKey::getCreatedAt).orderByDesc(ApiKey::getId);
        IPage<ApiKey> result = keys.selectPage(new Page<>(page, size), q);
        return new KeyPage(views(result.getRecords()), result.getTotal(), page, size, properties.maxRateLimit());
    }

    /** 批量转视图：所属用户一次查询（显式带当前租户）。 */
    private List<KeyView> views(List<ApiKey> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Set<Long> ids = rows.stream().map(ApiKey::getUserId).collect(Collectors.toSet());
        Map<Long, AppUser> byId = users.selectList(new LambdaQueryWrapper<AppUser>()
                        .eq(AppUser::getTenantId, TenantContext.require()).in(AppUser::getId, ids))
                .stream().collect(Collectors.toMap(AppUser::getId, Function.identity()));
        Instant now = Instant.now();
        return rows.stream().map(k -> {
            AppUser u = byId.get(k.getUserId());
            return new KeyView(k.getId(), k.getKeyId(), k.getName(), k.getAccess().name(), k.getRateLimit(),
                    k.getStatus(), k.getExpiresAt(), k.getExpiresAt() != null && !k.getExpiresAt().isAfter(now),
                    k.getCreatedAt(), k.getCreatedByName(), k.getLastUsedAt(), k.getLastUsedIp(), k.getRevokedAt(),
                    k.getRevokedByName(), u == null ? null : new UserRef(u.getUsername(), u.getDisplayName()));
        }).toList();
    }

    /** /me 下的接口只给租户用户本人：平台管理员（含代入身份）403。 */
    private static void requireTenantUser(AuthPrincipal actor) {
        if (actor == null || Roles.PLATFORM_ADMIN.equals(actor.role()) || actor.impersonating()
                || actor.tenantId() == null) {
            throw ApiException.forbidden("API_KEY_NOT_ALLOWED");
        }
    }

    /** 校验并去首尾空白的密钥名称（租户与平台密钥共用）。 */
    static String name(String raw) {
        String n = raw == null ? "" : raw.strip();
        int length = n.codePointCount(0, n.length());
        if (length < 1 || length > MAX_NAME) {
            throw ApiException.badRequest("INVALID_REQUEST", "apiKeyNameLength", MAX_NAME).with("path", "name");
        }
        if (n.codePoints().anyMatch(ApiKeyService::isControl)) {
            throw ApiException.badRequest("INVALID_REQUEST", "apiKeyNameControl").with("path", "name");
        }
        return n;
    }

    /** 控制字符与 Unicode 行 / 段分隔符。 */
    private static boolean isControl(int cp) {
        int t = Character.getType(cp);
        return t == Character.CONTROL || t == Character.LINE_SEPARATOR || t == Character.PARAGRAPH_SEPARATOR;
    }

    /** 解析访问级别，不合法 400（租户与平台密钥共用）。 */
    static ApiKeyAccess access(String raw) {
        if (raw != null) {
            for (ApiKeyAccess a : ApiKeyAccess.values()) {
                if (a.name().equals(raw)) {
                    return a;
                }
            }
        }
        throw ApiException.badRequest("INVALID_REQUEST", "apiKeyAccess").with("path", "access");
    }

    /** LIKE 字面匹配：转义 {@code \}、{@code %}、{@code _}（PostgreSQL 缺省转义符为反斜杠）。 */
    static String likeLiteral(String keyword) {
        return keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
