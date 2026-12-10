package dev.conduit.server.rules.runtime.builtin;

import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.DeviceTimer;
import dev.conduit.server.rules.runtime.Effects;
import dev.conduit.server.rules.runtime.KeyedProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 内置自检处理器 {@code builtin.device-counter}（始终注册，spec 7、12）：按设备统计属性消息、测点（含去重后）、
 * 最大 ts 与上下线次数，状态随槽存档落库，供 {@link DeviceCounterQuery} 读出，用来证明运行时在换主、重放、扩缩容后计数守恒。
 * 实例键固定 {@value #INSTANCE}；没有副作用与定时器。
 */
@Component
@ConditionalOnProperty(prefix = "conduit.rules.runtime", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DeviceCounterProcessor implements KeyedProcessor<Counter> {

    /** 处理器 id。 */
    public static final String ID = "builtin.device-counter";
    /** 固定的实例键。 */
    public static final String INSTANCE = "default";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Set<String> instanceKeys(DeviceEvent e) {
        return Set.of(INSTANCE);
    }

    @Override
    public Counter onMessage(DeviceEvent e, String instanceKey, Counter state, Effects fx) {
        return (state == null ? Counter.empty() : state).apply(e);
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
