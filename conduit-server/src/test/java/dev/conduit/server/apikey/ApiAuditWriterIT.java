package dev.conduit.server.apikey;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 调用审计写入与保留清理（V0.7-A spec 第 8 节）。刷写间隔设为 1 小时，使后台线程不与测试里的 {@code flush()} 抢记录。
 */
@TestPropertySource(properties = "conduit.api.audit.flush-interval=1h")
class ApiAuditWriterIT extends IntegrationTestBase {

    @Autowired
    ApiAuditQueue queue;

    @Autowired
    ApiAuditWriter writer;

    @Autowired
    PlatformTransactionManager txManager;

    private long tenant;
    private long key;

    @BeforeEach
    void setUp() {
        writer.flush();
        tenant = createTenant("aud-");
        key = insertKey(tenant);
    }

    private long insertKey(long tenantId) {
        String user = createUser(tenantId, Roles.TENANT_ADMIN, false);
        ApiKeyTokens.Generated g = ApiKeyTokens.generate(new SecureRandom());
        return jdbc.queryForObject("insert into api_key (tenant_id, user_id, key_id, secret_hash, name, access, "
                        + "rate_limit, created_by_name) values (?, ?, ?, ?, ?, 'FULL', 20, ?) returning id",
                Long.class, tenantId, userId(user), g.keyId(), g.secretHash(), unique("k"), user);
    }

    private static ApiCallRecord record(long tenantId, long keyId, String path, Instant at) {
        return new ApiCallRecord(tenantId, keyId, "GET", path, 200, 7, "10.0.0.1", at);
    }

    private List<Map<String, Object>> rows(long keyId) {
        return jdbc.queryForList("select * from api_call_log where api_key_id = ? order by id", keyId);
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    @Test
    void flushWritesBatch() {
        Instant at = now();
        queue.offer(record(tenant, key, "/a", at));
        queue.offer(new ApiCallRecord(tenant, key, "POST", "/b", 429, 0, null, at));
        queue.offer(record(tenant, key, "/c", at));
        assertThat(writer.flush()).isEqualTo(3);
        List<Map<String, Object>> rows = rows(key);
        assertThat(rows).extracting(r -> r.get("path")).containsExactly("/a", "/b", "/c");
        assertThat(rows.get(0)).containsEntry("tenant_id", tenant).containsEntry("method", "GET")
                .containsEntry("status", 200).containsEntry("duration_ms", 7).containsEntry("client_ip", "10.0.0.1")
                .containsEntry("called_at", Timestamp.from(at));
        assertThat(rows.get(1)).containsEntry("status", 429).containsEntry("client_ip", null);
    }

    @Test
    void deletedKeyRowSkippedRestOfBatchWritten() {
        long otherTenant = createTenant("aue-");
        long otherKey = insertKey(otherTenant);
        jdbc.update("delete from api_key where id = ?", key);
        queue.offer(record(tenant, key, "/gone1", now()));
        queue.offer(record(otherTenant, otherKey, "/ok1", now()));
        queue.offer(record(tenant, key, "/gone2", now()));
        queue.offer(record(otherTenant, otherKey, "/ok2", now()));
        assertThat(writer.flush()).isEqualTo(2);
        assertThat(rows(key)).isEmpty();
        assertThat(rows(otherKey)).extracting(r -> r.get("path")).containsExactly("/ok1", "/ok2");
    }

    @Test
    void queueFullDrops() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        ApiAuditQueue small = new ApiAuditQueue(new ApiKeyProperties(200, 20, 100,
                new ApiKeyProperties.Audit(2, Duration.ofDays(30), Duration.ofSeconds(1), 500)), meters,
                Clock.systemUTC());
        assertThat(small.offer(record(tenant, key, "/1", now()))).isTrue();
        assertThat(small.offer(record(tenant, key, "/2", now()))).isTrue();
        assertThat(small.offer(record(tenant, key, "/3", now()))).isFalse();
        assertThat(meters.get("conduit.api.audit.dropped").counter().count()).isEqualTo(1);
        assertThat(meters.get("conduit.api.audit.queue").gauge().value()).isEqualTo(2);
        assertThat(small.drain(10)).extracting(ApiCallRecord::path).containsExactly("/1", "/2");
        assertThat(small.size()).isZero();
    }

    @Test
    void purgeExpired() {
        Instant now = now();
        queue.offer(record(tenant, key, "/old", now.minus(31, ChronoUnit.DAYS)));
        queue.offer(record(tenant, key, "/kept", now.minus(29, ChronoUnit.DAYS)));
        writer.flush();
        assertThat(writer.purgeExpired()).isGreaterThanOrEqualTo(1);
        assertThat(rows(key)).extracting(r -> r.get("path")).containsExactly("/kept");
    }

    @Test
    void stopDrains() {
        ApiKeyProperties props = new ApiKeyProperties(200, 20, 100,
                new ApiKeyProperties.Audit(100, Duration.ofDays(30), Duration.ofHours(1), 2));
        ApiAuditQueue own = new ApiAuditQueue(props, new SimpleMeterRegistry(), Clock.systemUTC());
        ApiAuditWriter w = new ApiAuditWriter(jdbc, txManager, own, props, Clock.systemUTC());
        w.start();
        for (int i = 0; i < 5; i++) {
            own.offer(record(tenant, key, "/s" + i, now()));
        }
        w.stop();
        assertThat(w.isRunning()).isFalse();
        assertThat(rows(key)).hasSize(5);
    }
}
