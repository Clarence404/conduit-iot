package dev.conduit.server.rules.runtime.builtin;

import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.DeviceTimer;
import dev.conduit.server.rules.runtime.Effects;
import dev.conduit.server.rules.runtime.KeyedProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 内置副作用探针 {@code builtin.effect-probe}（仅 {@code conduit.rules.runtime.probe-effects=true} 时注册，spec 12）：
 * 与 {@link DeviceCounterProcessor} 用同一套去重计数，每当设备去重后的测点数越过 100 的整数倍 n×100，
 * 发出确定性键 {@code probe:<设备>:<n>} 的副作用，向 {@code rule_runtime_probe_effect} 插入一行。
 * 用于验证换主重放、栅栏之后「效果恰好一次」：每个键最终恰有一行。
 */
@Component
@ConditionalOnProperty(prefix = "conduit.rules.runtime", name = "probe-effects", havingValue = "true")
public class EffectProbeProcessor implements KeyedProcessor<Counter> {

    /** 处理器 id。 */
    public static final String ID = "builtin.effect-probe";
    /** 每隔多少个去重测点发一次探针。 */
    static final long STEP = 100;

    private final ProbeEffectMapper mapper;

    public EffectProbeProcessor(ProbeEffectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Set<String> instanceKeys(DeviceEvent e) {
        return Set.of(DeviceCounterProcessor.INSTANCE);
    }

    /** 应用计数；去重测点数跨过的每个 100 的倍数各发一次探针（一条消息可能跨过多个）。 */
    @Override
    public Counter onMessage(DeviceEvent e, String instanceKey, Counter state, Effects fx) {
        Counter before = state == null ? Counter.empty() : state;
        Counter after = before.apply(e);
        for (long n = before.dedupProperties() / STEP + 1; n <= after.dedupProperties() / STEP; n++) {
            String key = "probe:" + e.deviceKey() + ":" + n;
            fx.sideEffect(key, () -> mapper.insert(key, e.deviceKey()));
        }
        return after;
    }

    @Override
    public Counter onTimer(DeviceTimer t, String instanceKey, Counter state, Effects fx) {
        return state;
    }

    @Override
    public byte[] encode(Counter state) {
        return state.encode();
    }

    @Override
    public Counter decode(byte[] bytes) {
        return Counter.decode(bytes);
    }
}
