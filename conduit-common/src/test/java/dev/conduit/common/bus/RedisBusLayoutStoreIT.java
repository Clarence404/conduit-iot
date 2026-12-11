package dev.conduit.common.bus;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link RedisBusLayoutStore} 集成测试：真实 Redis，验证 Lua 的原子初始化与切换、TTL 与成员过滤。 */
class RedisBusLayoutStoreIT {

    static GenericContainer<?> redis;
    static LettuceConnectionFactory factory;
    static StringRedisTemplate template;
    RedisBusLayoutStore store;

    @BeforeAll
    static void start() {
        redis = new GenericContainer<>(DockerImageName.parse("redis:7.4.2")).withExposedPorts(6379);
        redis.start();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379)));
        factory.afterPropertiesSet();
        template = new StringRedisTemplate(factory);
    }

    @AfterAll
    static void stop() {
        factory.destroy();
        redis.stop();
    }

    @BeforeEach
    void clean() {
        template.getConnectionFactory().getConnection().serverCommands().flushAll();
        store = new RedisBusLayoutStore(template);
    }

    @Test
    void initIsAtomicUnderRace() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        CompletableFuture<BusLayout> a = CompletableFuture.supplyAsync(() -> {
            await(barrier);
            return store.initIfAbsent(16, false);
        });
        CompletableFuture<BusLayout> b = CompletableFuture.supplyAsync(() -> {
            await(barrier);
            return store.initIfAbsent(4, true);
        });
        BusLayout ra = a.get();
        BusLayout rb = b.get();
        assertThat(ra).isEqualTo(rb);
        assertThat(store.read()).contains(ra);
        assertThat(ra.epoch()).isEqualTo(1);
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void initUpgradingWritesPrevEpochZero() {
        BusLayout layout = store.initIfAbsent(16, true);
        assertThat(layout.epoch()).isEqualTo(1);
        assertThat(layout.streams()).isEqualTo(16);
        assertThat(layout.prevEpoch()).isEqualTo(0L);
        assertThat(layout.prevStreams()).isEqualTo(1);
        assertThat(layout.switchedAt()).isPositive();
    }

    @Test
    void initFreshHasNoPrev() {
        BusLayout layout = store.initIfAbsent(16, false);
        assertThat(layout.prevEpoch()).isNull();
        assertThat(layout.prevStreams()).isNull();
        assertThat(store.initIfAbsent(32, true)).isEqualTo(layout);
    }

    @Test
    void readEmptyWhenAbsent() {
        assertThat(store.read()).isEmpty();
    }

    @Test
    void switchDoublesAndSetsPrev() {
        store.initIfAbsent(16, false);
        BusLayout next = store.switchTo(32);
        assertThat(next.epoch()).isEqualTo(2);
        assertThat(next.streams()).isEqualTo(32);
        assertThat(next.prevEpoch()).isEqualTo(1L);
        assertThat(next.prevStreams()).isEqualTo(16);
        assertThat(next.switchedAt()).isCloseTo(store.redisTimeMillis(), org.assertj.core.data.Offset.offset(5000L));
        assertThat(store.read()).contains(next);
    }

    @Test
    void switchRejectsNonDouble() {
        store.initIfAbsent(16, false);
        assertThatThrownBy(() -> store.switchTo(64)).isInstanceOfSatisfying(LayoutConflictException.class,
                e -> assertThat(e.code()).isEqualTo("INVALID_STREAM_COUNT"));
        assertThatThrownBy(() -> store.switchTo(16)).isInstanceOfSatisfying(LayoutConflictException.class,
                e -> assertThat(e.code()).isEqualTo("INVALID_STREAM_COUNT"));
        assertThat(store.read().orElseThrow().epoch()).isEqualTo(1);
    }

    @Test
    void switchRejectsWhileInProgress() {
        store.initIfAbsent(16, true);
        assertThatThrownBy(() -> store.switchTo(32)).isInstanceOfSatisfying(LayoutConflictException.class,
                e -> assertThat(e.code()).isEqualTo("LAYOUT_SWITCH_IN_PROGRESS"));
    }

    @Test
    void clearPrevOnlyMatchingEpoch() {
        store.initIfAbsent(16, false);
        store.switchTo(32);
        store.clearPrev(5);
        assertThat(store.read().orElseThrow().prevEpoch()).isEqualTo(1L);
        store.clearPrev(1);
        BusLayout after = store.read().orElseThrow();
        assertThat(after.prevEpoch()).isNull();
        assertThat(after.prevStreams()).isNull();
        assertThat(after.epoch()).isEqualTo(2);
    }

    @Test
    void liveMembersExcludeStaleScores() {
        long now = store.redisTimeMillis();
        template.opsForZSet().add("conduit:transport:members", "fresh", now);
        template.opsForZSet().add("conduit:transport:members", "stale", now - 60_000);
        assertThat(store.liveTransportMembers()).containsExactly("fresh");
    }

    @Test
    void switchedSetHasTtl() {
        store.markSwitched(2, "t1");
        store.markSwitched(2, "t2");
        assertThat(store.switchedMembers(2)).containsExactlyInAnyOrder("t1", "t2");
        Long ttl = template.getExpire("conduit:bus:layout:switched:2");
        assertThat(ttl).isBetween(1L, 7L * 86400);
    }

    @Test
    void repeatedMarkRenewsTtl() {
        store.markSwitched(3, "t1");
        template.expire("conduit:bus:layout:switched:3", java.time.Duration.ofSeconds(100));
        store.markSwitched(3, "t1");
        Long ttl = template.getExpire("conduit:bus:layout:switched:3");
        assertThat(ttl).as("重复报告把 TTL 续满").isGreaterThan(7L * 86400 - 60);
        assertThat(store.switchedMembers(3)).containsExactly("t1");
    }

    @Test
    void sealIsRecordedOnceAndExistsWorks() {
        assertThat(store.sealedAt(1)).isEmpty();
        store.seal(1);
        long first = store.sealedAt(1).orElseThrow();
        store.seal(1);
        assertThat(store.sealedAt(1)).contains(first);
        assertThat(store.exists("conduit:bus:layout:sealed:1")).isTrue();
        assertThat(store.exists("nope")).isFalse();
        assertThat(List.of(first)).allMatch(v -> v > 0);
    }
}
