package dev.conduit.server.rules.runtime;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 处理器注册表，按 id 索引。id 重复说明配置错误，构造时直接失败（启动失败）。
 */
public final class ProcessorRegistry {

    private final Map<String, KeyedProcessor<?>> byId = new LinkedHashMap<>();

    /** @throws IllegalStateException 处理器 id 重复 */
    public ProcessorRegistry(List<KeyedProcessor<?>> processors) {
        for (KeyedProcessor<?> p : processors) {
            if (byId.putIfAbsent(p.id(), p) != null) {
                throw new IllegalStateException("处理器 id 重复：" + p.id());
            }
        }
    }

    /** 全部处理器（注册顺序）。 */
    public List<KeyedProcessor<?>> all() {
        return List.copyOf(byId.values());
    }

    /** 按 id 取处理器，未知返回 null。 */
    public KeyedProcessor<?> get(String id) {
        return byId.get(id);
    }
}
