package dev.conduit.common.bus;

import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link RedisStreamMessageBus} 单元测试（不连 Redis）：要求先读到布局的持有者在从未读成功时，
 * 单条与批量发布都失败且不发任何 Redis 命令——不能按「尚无布局」写旧单流（升级完成后没人读它，已 PUBACK 的消息会丢）。
 */
class RedisStreamMessageBusTest {

    /** 读布局总是失败的 store（模拟启动时 Redis 暂不可用）。 */
    static final class FailingStore implements BusLayoutStore {
        @Override public Optional<BusLayout> read() { throw new IllegalStateException("redis down"); }
        @Override public BusLayout initIfAbsent(int streams, boolean upgrading) { throw new UnsupportedOperationException(); }
        @Override public BusLayout switchTo(int newStreams) { throw new UnsupportedOperationException(); }
        @Override public void markSwitched(long epoch, String instanceId) { throw new UnsupportedOperationException(); }
        @Override public Set<String> switchedMembers(long epoch) { throw new UnsupportedOperationException(); }
        @Override public List<String> liveTransportMembers() { throw new UnsupportedOperationException(); }
        @Override public Optional<Long> sealedAt(long prevEpoch) { throw new UnsupportedOperationException(); }
        @Override public void seal(long prevEpoch) { throw new UnsupportedOperationException(); }
        @Override public void clearPrev(long expectedPrevEpoch) { throw new UnsupportedOperationException(); }
        @Override public long redisTimeMillis() { throw new UnsupportedOperationException(); }
        @Override public boolean exists(String key) { throw new UnsupportedOperationException(); }
    }

    private static RawMessage message(String deviceKey) {
        return new RawMessage("pk", deviceKey, MessageType.PROPERTY, new byte[]{1}, 1L, Map.of());
    }

    @Test
    void neverReadLayoutFailsPublishWithoutTouchingRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        BusLayoutHolder holder = new BusLayoutHolder(new FailingStore());
        holder.requireInitialRead();
        holder.refresh("t1");
        RedisStreamMessageBus bus = new RedisStreamMessageBus(redis,
                new MessageBusProperties("conduit:stream:up", "conduit:stream:dead", 1000, 1000, 0, Duration.ofSeconds(1)),
                holder);

        assertThatThrownBy(() -> bus.publish(message("d1")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("layout");
        List<PublishResult> results = bus.publish(List.of(message("d1"), message("d2")));
        assertThat(results).hasSize(2).noneMatch(PublishResult::succeeded);
        verifyNoInteractions(redis);
    }
}
