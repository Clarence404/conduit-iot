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
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 平台密钥的创建、列表、吊销与调用记录（spec 第 6 节）。只由 {@link PlatformApiKeyController} 调用，身份已由路径矩阵限定为
 * 平台管理员（代入令牌的角色是租户管理员，进不来；平台密钥自身不能调用管理接口）。所有平台管理员共同管理全部平台密钥。
 * <p>有效期必填（7 / 30 / 60 / 90 天，省略为 30，显式 null 为 400）；全平台最多 20 把有效密钥，已过期的不占数量与名称。
 * 日志只记 keyId、名称、访问级别与操作人。
 */
@Service
public class PlatformApiKeyService {

    private static final Logger log = LoggerFactory.getLogger(PlatformApiKeyService.class);

    /** 全平台最多的有效密钥数。 */
    static final int MAX_KEYS = 20;
    /** 单把密钥每秒请求数上限（与 V33 的约束一致）与缺省值。 */
    static final int MAX_RATE_LIMIT = 50;
    static final int DEFAULT_RATE_LIMIT = 10;
    /** 可选的有效天数与缺省值。 */
    static final Set<Integer> EXPIRES_DAYS = Set.of(7, 30, 60, 90);
    static final int DEFAULT_EXPIRES_DAYS = 30;
    private static final String ACTIVE = "ACTIVE";
    private static final String REVOKED = "REVOKED";

    private final PlatformApiKeyMapper keys;
    private final PlatformApiCallLogMapper callLogs;
    private final AppUserMapper users;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final SecureRandom random = new SecureRandom();

    public PlatformApiKeyService(PlatformApiKeyMapper keys, PlatformApiCallLogMapper callLogs, AppUserMapper users,
                                 ObjectMapper json, PlatformTransactionManager transactionManager) {
        this.keys = keys;
        this.callLogs = callLogs;
        this.users = users;
        this.json = json;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /**
     * 创建平台密钥，归属操作人；完整文本只在返回值中出现这一次。
     *
     * @param body 原始请求体（严格读取；用 {@code has("expiresInDays")} 区分省略与显式 null）
     * @throws ApiException 400 {@code UNKNOWN_FIELD} / {@code INVALID_REQUEST}（带 {@code path}）；
     *                      409 {@code TOO_MANY_API_KEYS} / {@code API_KEY_NAME_EXISTS}
     */
    public CreatedView create(AuthPrincipal actor, JsonNode body) {
        CreateRequest r = BatchRequestReader.read(json, body, CreateRequest.class);
        if (r == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "bodyEmpty").with("path", "body");
        }
        String name = ApiKeyService.name(r.name());
        ApiKeyAccess access = ApiKeyService.access(r.access());
        int rate = r.rateLimit() == null ? DEFAULT_RATE_LIMIT : r.rateLimit();
        if (rate < 1 || rate > MAX_RATE_LIMIT) {
            throw ApiException.badRequest("INVALID_REQUEST", "rateLimit", MAX_RATE_LIMIT).with("path", "rateLimit");
        }
        Integer days = body.has("expiresInDays") ? r.expiresInDays() : Integer.valueOf(DEFAULT_EXPIRES_DAYS);
        if (days == null || !EXPIRES_DAYS.contains(days)) {
            throw ApiException.badRequest("INVALID_REQUEST", "platformExpiresInDays").with("path", "expiresInDays");
        }

        PlatformApiKey k = new PlatformApiKey();
        k.setUserId(actor.userId());
        k.setName(name);
        k.setAccess(access);
        k.setRateLimit(rate);
        k.setStatus(ACTIVE);
        // 创建与过期时刻取同一应用时钟并截到微秒（库的精度）：恰好 90 天时不因时钟差或舍入撞上约束
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        k.setCreatedAt(now);
        k.setExpiresAt(now.plus(Duration.ofDays(days)));
        k.setCreatedByName(actor.username());
        ApiKeyTokens.Generated g = ApiKeyTokens.generatePlatform(random);
        k.setKeyId(g.keyId());
        k.setSecretHash(g.secretHash());
        tx.executeWithoutResult(status -> {
            keys.lockCreation();
            if (keys.countUsable() >= MAX_KEYS) {
                throw ApiException.conflict("TOO_MANY_API_KEYS", "perPlatform", MAX_KEYS);
            }
            if (keys.existsUsableName(name)) {
                throw ApiException.conflict("API_KEY_NAME_EXISTS");
            }
            // keyId 为 60 位随机数，至多几十把密钥：撞唯一约束的概率可忽略，不做重试
            keys.insert(k);
        });
        log.info("Platform API key created: keyId={} name={} access={} expiresInDays={} operator={}", k.getKeyId(),
                name, access, days, actor.username());
        return new CreatedView(view(k.getId()), g.token());
    }

    /**
     * 全部平台密钥（含已吊销、已过期），按创建时间倒序。
     *
     * @param keyword 名称或 keyId 包含（{@code %}、{@code _}、{@code \} 按字面）
     * @param status  {@code ACTIVE} / {@code REVOKED}，其他 400；过期由视图 {@code expired} 表示
     */
    public KeyPage list(String keyword, String status, int page, int size) {
        String st = status == null || status.isBlank() ? null : status.strip();
        if (st != null && !ACTIVE.equals(st) && !REVOKED.equals(st)) {
            throw ApiException.badRequest("INVALID_REQUEST", "apiKeyStatus").with("path", "status");
        }
        LambdaQueryWrapper<PlatformApiKey> q = new LambdaQueryWrapper<PlatformApiKey>()
                .eq(st != null, PlatformApiKey::getStatus, st);
        if (keyword != null && !keyword.isBlank()) {
            String k = ApiKeyService.likeLiteral(keyword.strip());
            q.and(w -> w.like(PlatformApiKey::getName, k).or().like(PlatformApiKey::getKeyId, k));
        }
        q.orderByDesc(PlatformApiKey::getCreatedAt).orderByDesc(PlatformApiKey::getId);
        IPage<PlatformApiKey> result = keys.selectPage(new Page<>(page, size), q);
        return new KeyPage(views(result.getRecords()), result.getTotal(), page, size, MAX_RATE_LIMIT);
    }

    /**
     * 吊销任一把未吊销的平台密钥，下一次请求即失效。
     *
     * @throws ApiException 404 不存在；409 {@code API_KEY_REVOKED}
     */
    public KeyView revoke(AuthPrincipal actor, long id) {
        PlatformApiKey k = require(id);
        int changed = keys.update(null, new LambdaUpdateWrapper<PlatformApiKey>()
                .set(PlatformApiKey::getStatus, REVOKED)
                .set(PlatformApiKey::getRevokedAt, Instant.now())
                .set(PlatformApiKey::getRevokedByName, actor.username())
                .eq(PlatformApiKey::getId, id)
                .eq(PlatformApiKey::getStatus, ACTIVE));
        if (changed == 0) {
            throw ApiException.conflict("API_KEY_REVOKED");
        }
        log.info("Platform API key revoked: keyId={} name={} access={} operator={}", k.getKeyId(), k.getName(),
                k.getAccess(), actor.username());
        return view(id);
    }

    /**
     * 一把平台密钥的调用记录，按调用时刻倒序。
     *
     * @param statusClass {@code 2xx} / {@code 4xx} / {@code 5xx} 或空，其他 400
     * @throws ApiException 404 密钥不存在
     */
    public PageView<CallView> calls(long id, String statusClass, int page, int size) {
        require(id);
        Integer from = ApiKeyService.statusFrom(statusClass);
        LambdaQueryWrapper<PlatformApiCallLog> q = new LambdaQueryWrapper<PlatformApiCallLog>()
                .eq(PlatformApiCallLog::getApiKeyId, id);
        if (from != null) {
            q.ge(PlatformApiCallLog::getStatus, from).lt(PlatformApiCallLog::getStatus, from + 100);
        }
        q.orderByDesc(PlatformApiCallLog::getCalledAt).orderByDesc(PlatformApiCallLog::getId);
        IPage<PlatformApiCallLog> result = callLogs.selectPage(new Page<>(page, size), q);
        return new PageView<>(result.getRecords().stream().map(c -> new CallView(c.getId(), c.getMethod(), c.getPath(),
                c.getStatus(), c.getDurationMs(), c.getClientIp(), c.getCalledAt())).toList(), result.getTotal(), page, size);
    }

    private PlatformApiKey require(long id) {
        PlatformApiKey k = keys.selectById(id);
        if (k == null) {
            throw ApiException.notFound("NOT_FOUND");
        }
        return k;
    }

    private KeyView view(long id) {
        return views(List.of(keys.selectById(id))).get(0);
    }

    /** 批量转视图；{@code user} 为创建人（只取没有租户的用户）。 */
    private List<KeyView> views(List<PlatformApiKey> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Set<Long> ids = rows.stream().map(PlatformApiKey::getUserId).collect(Collectors.toSet());
        Map<Long, AppUser> byId = users.selectList(new LambdaQueryWrapper<AppUser>()
                        .isNull(AppUser::getTenantId).in(AppUser::getId, ids))
                .stream().collect(Collectors.toMap(AppUser::getId, Function.identity()));
        Instant now = Instant.now();
        return rows.stream().map(k -> {
            AppUser u = byId.get(k.getUserId());
            return new KeyView(k.getId(), k.getKeyId(), k.getName(), k.getAccess().name(), k.getRateLimit(),
                    k.getStatus(), k.getExpiresAt(), !k.getExpiresAt().isAfter(now), k.getCreatedAt(),
                    k.getCreatedByName(), k.getLastUsedAt(), k.getLastUsedIp(), k.getRevokedAt(), k.getRevokedByName(),
                    u == null ? null : new UserRef(u.getUsername(), u.getDisplayName()));
        }).toList();
    }
}
