package dev.conduit.server.rules.runtime.builtin;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 探针副作用表 {@code rule_runtime_probe_effect}（平台级表）的写入。用 JdbcTemplate 而非 MyBatis：
 * 该表没有 tenant_id，不应经租户拦截器；调用发生在运行时的栅栏事务里，与存档共用同一连接。
 */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        prefix = "conduit.rules.runtime", name = "probe-effects", havingValue = "true")
public class ProbeEffectMapper {

    private final JdbcTemplate jdbc;

    public ProbeEffectMapper(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 插入一行探针效果，键已存在则不做任何事（换主重放时）。这是副作用动作的第一步写入，满足 Effects 的幂等约定。
     *
     * @return 影响行数（0 = 之前已做过）
     */
    public int insert(String effectKey, String deviceKey) {
        return jdbc.update("insert into rule_runtime_probe_effect (effect_key, device_key) values (?, ?) "
                + "on conflict (effect_key) do nothing", effectKey, deviceKey);
    }
}
