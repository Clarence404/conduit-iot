package dev.conduit.server.device;

import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class DeviceIdentityLookupIT extends IntegrationTestBase {

    @Autowired
    DeviceIdentityLookup lookup;

    @Autowired
    DeviceIdentityCache cache;

    @Autowired
    dev.conduit.server.tenant.system.DeviceIdentityMapper identityMapper;

    @Test
    void loadsFromDatabaseAndFillsCache() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");

        assertThat(cache.get(device.deviceKey())).isEmpty();
        DeviceIdentity identity = lookup.find(device.deviceKey()).orElseThrow();

        assertThat(identity.productKey()).isEqualTo(device.productKey());
        assertThat(identity.tenantId()).isEqualTo(device.tenantId());
        assertThat(cache.get(device.deviceKey())).contains(identity);
        assertThat(redis.getExpire(DeviceIdentityCache.key(device.deviceKey()))).isBetween(1L, 300L);
    }

    @Test
    void servesFromCacheWithoutDatabase() {
        DeviceIdentity cached = new DeviceIdentity(unique("dk"), 99, "ENABLED", "h", "s", "pk", "ACTIVE");
        cache.put(cached);

        assertThat(lookup.find(cached.deviceKey())).contains(cached);
    }

    @Test
    void unknownDeviceIsEmptyAndNotCached() {
        String dk = unique("dk");

        assertThat(lookup.find(dk)).isEmpty();
        assertThat(cache.get(dk)).isEmpty();
    }

    @Test
    void evictRemovesCacheEntry() {
        DeviceIdentity cached = new DeviceIdentity(unique("dk"), 1, "ENABLED", "h", "s", "pk", "ACTIVE");
        cache.put(cached);

        cache.evict(cached.deviceKey());

        assertThat(cache.get(cached.deviceKey())).isEmpty();
    }

    @Test
    void corruptCacheEntryFallsBackToDatabaseAndIsRepaired() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        redis.opsForValue().set(DeviceIdentityCache.key(device.deviceKey()), "{not json");

        DeviceIdentity identity = lookup.find(device.deviceKey()).orElseThrow();

        assertThat(identity.productKey()).isEqualTo(device.productKey());
        assertThat(cache.get(device.deviceKey())).contains(identity);
    }

    @Test
    void legacyCacheEntryIsTreatedAsMiss() {
        // V0.4-B 之前格式的条目（存哈希、没有校验值）：旧键里的从不被读取；即使出现在新键里也按未命中回源并改写为新格式
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        String key = DeviceIdentityCache.key(device.deviceKey());
        String legacy = ("{\"deviceKey\":\"%s\",\"tenantId\":7,\"status\":\"ENABLED\",\"secretHash\":\"h\","
                + "\"secretSalt\":\"s\",\"productKey\":\"pk\",\"tenantStatus\":\"ACTIVE\"}")
                .formatted(device.deviceKey());
        redis.opsForValue().set(DeviceIdentityCache.legacyKey(device.deviceKey()), legacy);
        assertThat(cache.get(device.deviceKey())).isEmpty();
        // 旧键是滚动升级期间旧版实例的条目，新版只读新键、不改动它
        assertThat(redis.opsForValue().get(DeviceIdentityCache.legacyKey(device.deviceKey()))).isEqualTo(legacy);
        redis.opsForValue().set(key, legacy);

        DeviceIdentity identity = lookup.findForMqtt(device.deviceKey()).orElseThrow();

        assertThat(identity.tenantId()).isEqualTo(device.tenantId());
        assertThat(identity.productKey()).isEqualTo(device.productKey());
        assertThat(identity.secretVerifier()).isNotNull();
        String rewritten = redis.opsForValue().get(key);
        assertThat(rewritten).contains("secretVerifier").doesNotContain("secretHash");

        // 批量读同样按未命中处理并删除旧条目
        String other = unique("dk");
        redis.opsForValue().set(DeviceIdentityCache.key(other), legacy.replace(device.deviceKey(), other));
        assertThat(cache.getAll(List.of(other))).isEmpty();
        assertThat(redis.hasKey(DeviceIdentityCache.key(other))).isFalse();
        assertThat(cache.get(device.deviceKey())).contains(identity);
    }

    @Test
    void evictRemovesBothNewAndLegacyKeys() {
        String a = unique("dk");
        String b = unique("dk");
        for (String dk : List.of(a, b)) {
            cache.put(new DeviceIdentity(dk, 1, "ENABLED", "v", "s", "pk", "ACTIVE"));
            redis.opsForValue().set(DeviceIdentityCache.legacyKey(dk), "{\"deviceKey\":\"" + dk + "\"}");
        }
        assertThat(DeviceIdentityCache.key(a)).startsWith("conduit:auth:")
                .isNotEqualTo(DeviceIdentityCache.legacyKey(a));

        cache.evict(a);
        assertThat(redis.hasKey(DeviceIdentityCache.key(a))).isFalse();
        assertThat(redis.hasKey(DeviceIdentityCache.legacyKey(a))).isFalse();
        assertThat(redis.hasKey(DeviceIdentityCache.key(b))).isTrue();

        cache.evictAll(List.of(b));
        assertThat(redis.hasKey(DeviceIdentityCache.key(b))).isFalse();
        assertThat(redis.hasKey(DeviceIdentityCache.legacyKey(b))).isFalse();
    }

    @Test
    void cachedJsonNeverContainsHash() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        jdbc.update("update device set pending_secret_hash = ?, pending_secret_salt = ?, pending_rotation_id = ? "
                + "where device_key = ?", secretHasher.hash("n3w", "11"), "11", "r-cache", device.deviceKey());
        String hash = jdbc.queryForObject("select secret_hash from device where device_key = ?", String.class,
                device.deviceKey());

        lookup.findForMqtt(device.deviceKey()).orElseThrow();

        String json = redis.opsForValue().get(DeviceIdentityCache.key(device.deviceKey()));
        assertThat(json).isNotNull()
                .doesNotContain(hash)
                .doesNotContain(secretHasher.hash("n3w", "11"))
                .doesNotContain("secretHash")
                .contains(secretHasher.verifier(hash));
    }

    @Test
    void sqlVerifierEqualsJavaVerifier() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        String salt = jdbc.queryForObject("select secret_salt from device where device_key = ?", String.class,
                device.deviceKey());

        DeviceIdentity identity = dev.conduit.server.tenant.TenantContext.callAsSystem("test",
                () -> identityMapper.findIdentity(device.deviceKey()));

        assertThat(identity.secretVerifier()).isEqualTo(secretHasher.verifier(secretHasher.hash(device.secret(), salt)));
        assertThat(secretHasher.matchesVerifier(device.secret(), identity.secretSalt(), identity.secretVerifier()))
                .isTrue();
        assertThat(identity.pendingVerifier()).isNull();
        assertThat(identity.hasPending()).isFalse();
    }

    @Test
    void pendingColumnsLoadedIntoIdentity() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        long deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class,
                device.deviceKey());
        String pendingSalt = secretHasher.newSalt();
        jdbc.update("update device set pending_secret_hash = ?, pending_secret_salt = ?, pending_rotation_id = ? "
                        + "where id = ?", secretHasher.hash("n3w", pendingSalt), pendingSalt, "r-pending", deviceId);

        DeviceIdentity one = dev.conduit.server.tenant.TenantContext.callAsSystem("test",
                () -> identityMapper.findIdentity(device.deviceKey()));
        List<DeviceIdentity> many = dev.conduit.server.tenant.TenantContext.callAsSystem("test",
                () -> identityMapper.findIdentities(List.of(device.deviceKey())));

        assertThat(one.deviceId()).isEqualTo(deviceId);
        assertThat(one.pendingSalt()).isEqualTo(pendingSalt);
        assertThat(one.pendingRotationId()).isEqualTo("r-pending");
        assertThat(one.pendingVerifier()).isEqualTo(secretHasher.verifier(secretHasher.hash("n3w", pendingSalt)));
        assertThat(one.hasPending()).isTrue();
        assertThat(many).containsExactly(one);
    }

    @Test
    void cacheGetAllHandlesFullPartialNoneAndEmpty() {
        DeviceIdentity a = new DeviceIdentity(unique("dk"), 1, "ENABLED", "h", "s", "pk", "ACTIVE");
        DeviceIdentity b = new DeviceIdentity(unique("dk"), 1, "ENABLED", "h", "s", "pk", "ACTIVE");
        String missing = unique("dk");
        cache.put(a);
        cache.put(b);

        assertThat(cache.getAll(List.of(a.deviceKey(), b.deviceKey())))
                .containsOnlyKeys(a.deviceKey(), b.deviceKey()).containsEntry(a.deviceKey(), a);
        assertThat(cache.getAll(List.of(a.deviceKey(), missing, a.deviceKey())))
                .containsOnlyKeys(a.deviceKey());
        assertThat(cache.getAll(List.of(missing))).isEmpty();
        assertThat(cache.getAll(List.of())).isEmpty();
    }

    @Test
    void cacheGetAllTreatsCorruptEntryAsMissAndEvictsIt() {
        String dk = unique("dk");
        redis.opsForValue().set(DeviceIdentityCache.key(dk), "{not json");

        assertThat(cache.getAll(List.of(dk))).isEmpty();
        assertThat(redis.hasKey(DeviceIdentityCache.key(dk))).isFalse();
    }

    @Test
    void findAllServesCachedFromCacheAndLoadsOnlyMissesFromDatabaseThenFillsCache() {
        // 缓存里放一个与数据库无关的身份（租户 99）：能原样取回说明命中缓存、没有回源
        TestDevice fromDb = createDevice(defaultTenantId(), "ENABLED");
        DeviceIdentity cached = new DeviceIdentity(unique("dk"), 99, "ENABLED", "h", "s", "pk", "ACTIVE");
        cache.put(cached);
        String unknown = unique("dk");

        Map<String, DeviceIdentity> found = lookup.findAll(List.of(cached.deviceKey(), fromDb.deviceKey(), unknown));

        assertThat(found).containsOnlyKeys(cached.deviceKey(), fromDb.deviceKey());
        assertThat(found.get(cached.deviceKey())).isEqualTo(cached);
        assertThat(found.get(fromDb.deviceKey()).tenantId()).isEqualTo(fromDb.tenantId());
        assertThat(cache.get(fromDb.deviceKey())).contains(found.get(fromDb.deviceKey()));
        assertThat(cache.get(unknown)).isEmpty();
    }

    @Test
    void findAllFallsBackToDatabaseWhenCacheBatchReadFails() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        DeviceIdentityCache failing = org.mockito.Mockito.mock(DeviceIdentityCache.class);
        org.mockito.Mockito.when(failing.getAll(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("down"));
        DeviceIdentityLookup degraded = new DeviceIdentityLookup(failing, identityMapper);

        Map<String, DeviceIdentity> found = degraded.findAll(List.of(device.deviceKey()));

        assertThat(found).containsOnlyKeys(device.deviceKey());
        // 缓存不可用时不应再逐条尝试回填
        org.mockito.Mockito.verify(failing, org.mockito.Mockito.never())
                .put(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(failing, org.mockito.Mockito.never())
                .putAll(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void findAllLoadsAllMissesInOneSystemModeEntryAndFillsCacheWithTtl(CapturedOutput output) {
        // 缓存同时过期时一批可能有上千台设备未命中：必须一次进入系统模式、批量回源，而不是逐台查询并逐台记 INFO
        TestDevice a = createDevice(defaultTenantId(), "ENABLED");
        TestDevice b = createDevice(defaultTenantId(), "DISABLED");
        TestDevice c = createDevice(defaultTenantId(), "ENABLED");
        String unknown = unique("dk");
        int before = countOccurrences(output.getOut(), "系统模式: pipeline-identity");

        Map<String, DeviceIdentity> found = lookup.findAll(
                List.of(a.deviceKey(), b.deviceKey(), unknown, c.deviceKey(), a.deviceKey()));

        assertThat(found).containsOnlyKeys(a.deviceKey(), b.deviceKey(), c.deviceKey());
        assertThat(found.get(b.deviceKey()).status()).isEqualTo("DISABLED");
        assertThat(found.get(c.deviceKey()).productKey()).isEqualTo(c.productKey());
        assertThat(countOccurrences(output.getOut(), "系统模式: pipeline-identity") - before).isEqualTo(1);
        for (TestDevice d : List.of(a, b, c)) {
            assertThat(cache.get(d.deviceKey())).contains(found.get(d.deviceKey()));
            assertThat(redis.getExpire(DeviceIdentityCache.key(d.deviceKey()))).isBetween(1L, 300L);
        }
        assertThat(cache.get(unknown)).isEmpty();
    }

    @Test
    void mapperFindIdentitiesReturnsOnlyExistingDevices() {
        TestDevice a = createDevice(defaultTenantId(), "ENABLED");
        TestDevice b = createDevice(defaultTenantId(), "ENABLED");

        List<DeviceIdentity> rows = dev.conduit.server.tenant.TenantContext.callAsSystem("test",
                () -> identityMapper.findIdentities(List.of(a.deviceKey(), unique("dk"), b.deviceKey())));

        assertThat(rows).extracting(DeviceIdentity::deviceKey).containsExactlyInAnyOrder(a.deviceKey(), b.deviceKey());
        assertThat(rows).contains(dev.conduit.server.tenant.TenantContext.callAsSystem("test",
                () -> identityMapper.findIdentity(a.deviceKey())));
    }

    private static int countOccurrences(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }

    @Test
    void batchLookupCarriesGatewayDeviceId() {
        TestDevice gateway = createDevice(defaultTenantId(), "ENABLED");
        TestDevice child = createDevice(defaultTenantId(), "ENABLED");
        long gwId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, gateway.deviceKey());
        jdbc.update("update device set gateway_device_id = ? where device_key = ?", gwId, child.deviceKey());

        Map<String, DeviceIdentity> found = lookup.findAll(List.of(gateway.deviceKey(), child.deviceKey()));

        assertThat(found.get(child.deviceKey()).gatewayDeviceId()).isEqualTo(gwId);
        assertThat(found.get(gateway.deviceKey()).gatewayDeviceId()).isNull();
        assertThat(cache.get(child.deviceKey()).orElseThrow().gatewayDeviceId()).isEqualTo(gwId);
    }
}
