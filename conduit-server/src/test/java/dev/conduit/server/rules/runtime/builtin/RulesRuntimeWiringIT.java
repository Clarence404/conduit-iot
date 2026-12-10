package dev.conduit.server.rules.runtime.builtin;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.bus.BusLayoutService;
import dev.conduit.server.rules.runtime.ProcessorRegistry;
import dev.conduit.server.rules.runtime.StreamAllocator;
import dev.conduit.server.rules.runtime.StreamWorkerManager;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 规则运行时按生产装配启用（测试配置默认关闭）：完整的 Spring 上下文里分配器、处理线程管理器、处理器注册表都能装配并启动，
 * 注册表含 {@code builtin.device-counter}、默认不含 {@code builtin.effect-probe}；
 * 经总线（当前布局）写几条遥测后，存档里的去重计数可由 {@link DeviceCounterQuery} 读到。
 * <p>
 * 类结束后关闭上下文（{@code @DirtiesContext}）：否则这个上下文里的分配器与处理线程会留在缓存中继续抢流、
 * 读流，干扰同一 JVM 里其他自行构造处理线程的测试（如 StreamWorkerIT）。
 */
@TestPropertySource(properties = {
        "conduit.rules.runtime.enabled=true",
        "conduit.rules.runtime.poll=200ms",
        "conduit.rules.runtime.checkpoint-interval=500ms",
        "conduit.bus.layout.enabled=true",
        "conduit.bus.initial-streams=4"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RulesRuntimeWiringIT extends IntegrationTestBase {

    @Autowired
    ProcessorRegistry registry;
    @Autowired
    StreamAllocator allocator;
    @Autowired
    StreamWorkerManager workers;
    @Autowired
    BusLayoutService layout;
    @Autowired
    MessageBus bus;
    @Autowired
    DeviceCounterQuery query;

    @Test
    void runtimeStartsAndCountsDedupedTelemetry() {
        assertThat(registry.get(DeviceCounterProcessor.ID)).isNotNull();
        assertThat(registry.get(EffectProbeProcessor.ID)).isNull();

        await().atMost(15, TimeUnit.SECONDS).until(layout::layoutReady);
        await().atMost(20, TimeUnit.SECONDS).until(() -> !workers.activeStreams().isEmpty());

        long tenant = createTenant("wire");
        TestDevice d = createDevice(tenant, "ENABLED");
        long base = System.currentTimeMillis() - 60_000;
        for (long ts : new long[]{base, base + 1000, base + 1000, base + 2000}) {
            bus.publish(new RawMessage(d.productKey(), d.deviceKey(), MessageType.PROPERTY,
                    "{\"ts\":%d,\"params\":{\"v\":1}}".formatted(ts).getBytes(StandardCharsets.UTF_8),
                    System.currentTimeMillis(), Map.of()));
        }

        await().atMost(30, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(query.find(d.deviceKey())).isPresent();
            Counter c = query.find(d.deviceKey()).get().counter();
            assertThat(c.messages()).isEqualTo(4);
            assertThat(c.rawProperties()).isEqualTo(4);
            assertThat(c.dedupProperties()).isEqualTo(3);
            assertThat(c.maxTs()).isEqualTo(base + 2000);
        });
        assertThat(allocator.heldTokens()).isNotEmpty();
    }
}
