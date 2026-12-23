package dev.conduit.server.apikey;

import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V31 API 密钥表结构（V0.7-A spec 第 4 节）：访问级别、限流、吊销一致性约束，key_id 唯一、
 * 用户删除级联、租户过滤与计数查询，实体经 Mapper 往返。
 */
class ApiKeySchemaIT extends IntegrationTestBase {

    @Autowired
    ApiKeyMapper keys;

    @Autowired
    ApiCallLogMapper logs;

    private long user(long tenantId) {
        return userId(createUser(tenantId, "TENANT_ADMIN", false));
    }

    private long insertKey(long tenantId, long userId, String keyId, String name, String access, int rate,
                           String status, Instant expiresAt, Instant revokedAt) {
        return jdbc.queryForObject("""
                insert into api_key (tenant_id, user_id, key_id, secret_hash, name, access, rate_limit, status,
                    expires_at, revoked_at, created_by_name)
                values (?, ?, ?, ?, ?, ?, ?, ?, cast(? as timestamptz), cast(? as timestamptz), 'tester')
                returning id
                """, Long.class, tenantId, userId, keyId, "0".repeat(64), name, access, rate, status,
                expiresAt == null ? null : expiresAt.toString(), revokedAt == null ? null : revokedAt.toString());
    }

    private long activeKey(long tenantId, long userId, String name) {
        return insertKey(tenantId, userId, unique("k"), name, "FULL", 20, "ACTIVE", null, null);
    }

    private void insertLog(long tenantId, long apiKeyId) {
        jdbc.update("""
                insert into api_call_log (tenant_id, api_key_id, method, path, status, duration_ms, called_at)
                values (?, ?, 'GET', '/api/v1/devices', 200, 5, now())
                """, tenantId, apiKeyId);
    }

    private void assertViolates(String constraint, Runnable insert) {
        assertThatThrownBy(insert::run)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(constraint);
    }

    @Test
    void accessCheck() {
        long tenant = createTenant("ak");
        long user = user(tenant);
        insertKey(tenant, user, unique("k"), "只读", "READ_ONLY", 20, "ACTIVE", null, null);
        assertViolates("ck_api_key_access",
                () -> insertKey(tenant, user, unique("k"), "越权", "ADMIN", 20, "ACTIVE", null, null));
    }

    @Test
    void rateCheck() {
        long tenant = createTenant("ak");
        long user = user(tenant);
        insertKey(tenant, user, unique("k"), "下限", "FULL", 1, "ACTIVE", null, null);
        insertKey(tenant, user, unique("k"), "上限", "FULL", 1000, "ACTIVE", null, null);
        for (int rate : new int[]{0, 1001}) {
            assertViolates("ck_api_key_rate",
                    () -> insertKey(tenant, user, unique("k"), "超限", "FULL", rate, "ACTIVE", null, null));
        }
    }

    @Test
    void revokedConsistency() {
        long tenant = createTenant("ak");
        long user = user(tenant);
        insertKey(tenant, user, unique("k"), "已吊销", "FULL", 20, "REVOKED", null, Instant.now());
        assertViolates("ck_api_key_revoked",
                () -> insertKey(tenant, user, unique("k"), "缺时刻", "FULL", 20, "REVOKED", null, null));
        assertViolates("ck_api_key_revoked",
                () -> insertKey(tenant, user, unique("k"), "多时刻", "FULL", 20, "ACTIVE", null, Instant.now()));
    }

    @Test
    void keyIdUnique() {
        long a = createTenant("ak");
        long b = createTenant("ak");
        long userA = user(a);
        long userB = user(b);
        String keyId = unique("k");
        insertKey(a, userA, keyId, "甲", "FULL", 20, "ACTIVE", null, null);
        assertViolates("api_key_key_id_key",
                () -> insertKey(b, userB, keyId, "乙", "FULL", 20, "ACTIVE", null, null));
    }

    @Test
    void deleteUserCascadesKeysAndLogs() {
        long tenant = createTenant("ak");
        long user = user(tenant);
        long key = activeKey(tenant, user, "级联");
        insertLog(tenant, key);
        jdbc.update("delete from app_user where id = ?", user);
        assertThat(jdbc.queryForObject("select count(*) from api_key where id = ?", Long.class, key)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from api_call_log where api_key_id = ?", Long.class, key))
                .isZero();
    }

    @Test
    void tenantFilterHidesOtherTenant() {
        long a = createTenant("ak");
        long b = createTenant("ak");
        long key = activeKey(a, user(a), "甲的密钥");
        insertLog(a, key);
        TenantContext.set(b);
        assertThat(keys.selectList(null)).isEmpty();
        assertThat(keys.selectById(key)).isNull();
        assertThat(logs.selectList(null)).isEmpty();
        assertThat(keys.countActive()).isZero();
        TenantContext.set(a);
        assertThat(keys.selectList(null)).extracting(ApiKey::getId).containsExactly(key);
        assertThat(logs.selectList(null)).extracting(ApiCallLog::getApiKeyId).containsExactly(key);
        assertThat(keys.lockTenant(a)).isEqualTo(a);
    }

    @Test
    void countActiveByUserIncludesExpired() {
        long tenant = createTenant("ak");
        long user = user(tenant);
        long other = user(tenant);
        activeKey(tenant, user, "有效");
        insertKey(tenant, user, unique("k"), "过期", "FULL", 20, "ACTIVE",
                Instant.now().minus(1, ChronoUnit.DAYS), null);
        insertKey(tenant, user, unique("k"), "吊销", "FULL", 20, "REVOKED", null, Instant.now());
        activeKey(tenant, other, "他人");
        TenantContext.set(tenant);
        assertThat(keys.countActiveByUser(user)).isEqualTo(2);
        assertThat(keys.countActive()).isEqualTo(3);
        assertThat(keys.existsActiveName(user, "过期")).isTrue();
        assertThat(keys.existsActiveName(user, "吊销")).isFalse();
        assertThat(keys.existsActiveName(user, "他人")).isFalse();
    }

    /** 实体经 Mapper 写入与读出（含租户拦截器改写），未赋值的列取数据库缺省值。 */
    @Test
    void entitiesRoundTrip() {
        long tenant = createTenant("ak");
        long user = user(tenant);
        TenantContext.set(tenant);
        Instant expires = Instant.now().plus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);

        ApiKey k = new ApiKey();
        k.setTenantId(tenant);
        k.setUserId(user);
        k.setKeyId(unique("k"));
        k.setSecretHash("a".repeat(64));
        k.setName("往返");
        k.setAccess(ApiKeyAccess.READ_ONLY);
        k.setRateLimit(30);
        k.setExpiresAt(expires);
        k.setCreatedByName("tester");
        keys.insert(k);
        ApiKey back = keys.selectById(k.getId());
        assertThat(back.getKeyId()).isEqualTo(k.getKeyId());
        assertThat(back.getSecretHash()).isEqualTo(k.getSecretHash());
        assertThat(back.getAccess()).isEqualTo(ApiKeyAccess.READ_ONLY);
        assertThat(back.getRateLimit()).isEqualTo(30);
        assertThat(back.getStatus()).isEqualTo("ACTIVE");
        assertThat(back.getExpiresAt()).isEqualTo(expires);
        assertThat(back.getCreatedAt()).isNotNull();
        assertThat(back.getRevokedAt()).isNull();

        ApiCallLog log = new ApiCallLog();
        log.setTenantId(tenant);
        log.setApiKeyId(k.getId());
        log.setMethod("GET");
        log.setPath("/api/v1/devices");
        log.setStatus(200);
        log.setDurationMs(12);
        log.setClientIp("unknown");
        log.setCalledAt(expires);
        logs.insert(log);
        ApiCallLog read = logs.selectById(log.getId());
        assertThat(read.getPath()).isEqualTo("/api/v1/devices");
        assertThat(read.getStatus()).isEqualTo(200);
        assertThat(read.getDurationMs()).isEqualTo(12);
        assertThat(read.getCalledAt()).isEqualTo(expires);
    }
}
