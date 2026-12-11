package dev.conduit.server.rules.runtime;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V21 规则运行时表结构的集成测试：槽号约束由数据库强制；五张表都是平台级表，租户拦截器不加 tenant_id 条件
 * （普通租户上下文也能读写）；确定性副作用键唯一。
 */
class RulesRuntimeSchemaIT extends IntegrationTestBase {

    private static final List<String> TABLES = List.of("rule_runtime_member", "rule_stream_lease",
            "rule_stream_checkpoint", "rule_slot_state", "rule_runtime_probe_effect");

    @Autowired
    MybatisPlusInterceptor interceptor;

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from rule_slot_state");
        jdbc.update("delete from rule_runtime_probe_effect");
    }

    @Test
    void slotRangeIsEnforced() {
        String insert = "insert into rule_slot_state (slot, epoch, applied_id, state, updated_at) values (?, 1, '0-0', ?, now())";
        jdbc.update(insert, 0, new byte[]{1});
        jdbc.update(insert, 1023, new byte[]{1});
        assertThatThrownBy(() -> jdbc.update(insert, 1024, new byte[]{1}))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(insert, -1, new byte[]{1}))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void tablesAreTenantFree() {
        TenantLineInnerInterceptor tenantInterceptor = interceptor.getInterceptors().stream()
                .filter(TenantLineInnerInterceptor.class::isInstance)
                .map(TenantLineInnerInterceptor.class::cast).findFirst().orElseThrow();
        for (String table : TABLES) {
            assertThat(tenantInterceptor.getTenantLineHandler().ignoreTable(table))
                    .as("%s 应在 TENANT_FREE_TABLES 中", table).isTrue();
            assertThat(jdbc.queryForObject("select count(*) from " + table + " where false", Integer.class)).isZero();
        }
    }

    @Test
    void probeEffectKeyIsUnique() {
        String insert = "insert into rule_runtime_probe_effect (effect_key, device_key) values (?, ?)";
        jdbc.update(insert, "k1", "d1");
        assertThatThrownBy(() -> jdbc.update(insert, "k1", "d1")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void replayJobHasCursors() {
        assertThat(jdbc.queryForObject("""
                select data_type from information_schema.columns
                 where table_name = 'telemetry_replay_job' and column_name = 'cursors'
                """, String.class)).isEqualTo("jsonb");
    }
}
