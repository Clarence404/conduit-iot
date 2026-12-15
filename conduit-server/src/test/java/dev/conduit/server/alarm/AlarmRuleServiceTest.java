package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.web.ApiException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@link AlarmRuleService} 的并发边界：启停时规则恰好被删除，应是 404 而不是 500。 */
class AlarmRuleServiceTest {

    @Test
    void setEnabledOnConcurrentlyDeletedRuleIsNotFound() {
        // Lambda 条件需要实体的表信息缓存（不起 Spring 时手工初始化）
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AlarmRuleEntity.class);
        AlarmRuleMapper rules = mock(AlarmRuleMapper.class);
        AlarmRuleEntity e = new AlarmRuleEntity();
        e.setId(7L);
        e.setTenantId(1L);
        e.setType("OFFLINE");
        e.setEnabled(true);
        // 读到规则，更新时它已被并发删除（更新 0 行），之后再读为 null
        when(rules.selectOne(any())).thenReturn(e);
        when(rules.update(any(), any())).thenReturn(0);
        when(rules.selectById(7L)).thenReturn(null);
        AlarmRuleService service = new AlarmRuleService(rules, null, null, null, null, null, null, null, null,
                new ObjectMapper(), Clock.systemUTC());
        AuthPrincipal actor = new AuthPrincipal(1, 1L, "u", Roles.TENANT_ADMIN);

        assertThatThrownBy(() -> service.setEnabled(actor, 7L, false)).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.status()).isEqualTo(HttpStatus.NOT_FOUND));
    }
}
