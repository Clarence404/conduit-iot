package dev.conduit.server.rules.runtime.builtin;

import dev.conduit.common.message.MessageType;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.InMemoryEffects;
import dev.conduit.server.rules.runtime.SlotState;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 探针处理器的单元测试：确定性键、跨多个整百只发各自的键、默认不注册。 */
class EffectProbeProcessorTest {

    private static DeviceEvent prop(long ts, int props) {
        Map<String, Object> p = new HashMap<>();
        for (int i = 0; i < props; i++) {
            p.put("p" + i, 1);
        }
        return new DeviceEvent("1-0", 1, "pk", "dk", MessageType.PROPERTY, ts, ts, p, false);
    }

    @Test
    void probeEmitsDeterministicKeysEvery100() {
        ProbeEffectMapper mapper = mock(ProbeEffectMapper.class);
        EffectProbeProcessor probe = new EffectProbeProcessor(mapper);
        InMemoryEffects effects = new InMemoryEffects();
        SlotState slot = new SlotState(0);
        Counter c = null;
        // 每条 40 个测点：第 3 条累计 120 越过 100，第 5 条累计 200，第 8 条累计 320 越过 300
        for (int i = 1; i <= 8; i++) {
            c = probe.onMessage(prop(1000L * i, 40), "default", c, effects.create(slot, "dk", probe.id()));
        }
        assertThat(effects.effectKeys()).containsExactly("probe:dk:1", "probe:dk:2", "probe:dk:3");
        verify(mapper, times(3)).insert(anyString(), anyString());
        verify(mapper).insert("probe:dk:2", "dk");
        // 重复的 ts 不推进计数，不会再发
        c = probe.onMessage(prop(8000L, 40), "default", c, effects.create(slot, "dk", probe.id()));
        assertThat(effects.effectKeys()).hasSize(3);
        // 一条消息跨过多个整百：各发各的键
        probe.onMessage(prop(9000L, 300), "default", c, effects.create(slot, "dk", probe.id()));
        assertThat(effects.effectKeys()).endsWith("probe:dk:4", "probe:dk:5", "probe:dk:6");
    }

    @Test
    void probeDisabledByDefault() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withUserConfiguration(DeviceCounterProcessor.class, ProbeEffectMapper.class,
                        EffectProbeProcessor.class);
        runner.run(ctx -> {
            assertThat(ctx).hasSingleBean(DeviceCounterProcessor.class);
            assertThat(ctx).doesNotHaveBean(EffectProbeProcessor.class);
            assertThat(ctx).doesNotHaveBean(ProbeEffectMapper.class);
        });
        runner.withPropertyValues("conduit.rules.runtime.probe-effects=true").run(ctx -> {
            assertThat(ctx).hasSingleBean(EffectProbeProcessor.class);
            assertThat(ctx.getBeansOfType(dev.conduit.server.rules.runtime.KeyedProcessor.class).values()
                    .stream().map(p -> p.id()).toList())
                    .containsExactlyInAnyOrder("builtin.device-counter", "builtin.effect-probe");
        });
    }
}
