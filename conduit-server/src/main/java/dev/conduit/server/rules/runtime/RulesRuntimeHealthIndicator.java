package dev.conduit.server.rules.runtime;

import dev.conduit.server.rules.runtime.RulesRuntimeDtos.StreamView;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 健康组件 {@code rulesRuntime}：明细为本实例持有的流、各自积压与存档时间。
 * <b>永远报 UP</b>：规则运行时出问题不能让入库实例被摘掉（spec 第 8 节），读取失败只在明细 {@code error} 里说明。
 */
@Component
public class RulesRuntimeHealthIndicator implements HealthIndicator {

    private final RulesRuntimeService service;
    private final ObjectProvider<StreamAllocator> allocator;

    public RulesRuntimeHealthIndicator(RulesRuntimeService service, ObjectProvider<StreamAllocator> allocator) {
        this.service = service;
        this.allocator = allocator;
    }

    @Override
    public Health health() {
        Health.Builder b = Health.up();
        StreamAllocator a = allocator.getIfAvailable();
        List<Map<String, Object>> held = new ArrayList<>();
        b.withDetail("enabled", a != null);
        try {
            if (a != null) {
                long now = System.currentTimeMillis();
                for (StreamView s : service.status().streams()) {
                    if (!a.instanceId().equals(s.owner())) {
                        continue;
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("stream", "e" + s.epoch() + ":" + s.index());
                    m.put("lagMs", s.lagMs());
                    m.put("lagRatio", s.lagRatio());
                    m.put("checkpointAgeMs", s.checkpointAt() == null ? null : now - s.checkpointAt());
                    held.add(m);
                }
            }
        } catch (RuntimeException e) {
            b.withDetail("error", e.getClass().getSimpleName());
        }
        return b.withDetail("streams", held).build();
    }
}
