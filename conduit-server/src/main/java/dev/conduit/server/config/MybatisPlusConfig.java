package dev.conduit.server.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.DataPermissionInterceptor;
import dev.conduit.server.authorization.ScopeDataPermissionHandler;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import dev.conduit.server.tenant.TenantContext;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Set;
import java.util.UUID;

/**
 * MyBatis-Plus 配置：为 PostgreSQL 访问自动追加租户条件（多租户隔离）并启用分页。
 */
@Configuration(proxyBeanMethods = false)
public class MybatisPlusConfig {

    /** 不按租户过滤的表：租户表本身、登录时需要全局查找的用户表，平台级的遥测重放任务表与退役设备 Key 保留表（均无 tenant_id 过滤）。 */
    static final Set<String> TENANT_FREE_TABLES = Set.of("tenant", "app_user", "telemetry_replay_job",
            "device_key_tombstone", "rule_runtime_member", "rule_stream_lease", "rule_stream_checkpoint",
            "rule_slot_state", "rule_runtime_probe_effect",
            // 平台密钥与其调用记录：没有租户，只由 apikey 包的平台密钥代码访问
            "platform_api_key", "platform_api_call_log");

    /**
     * 租户拦截器会给 TENANT_FREE_TABLES 之外的表的 SQL 自动加上 tenant_id = 当前租户。
     * 租户取自 {@link TenantContext#require()}：线程未绑定租户时执行 SQL 会抛 IllegalStateException，
     * 因此后台任务必须用 TenantContext.runAs/callAs 显式绑定。
     */
    @Bean
    MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new TenantLineInnerInterceptor(new TenantLineHandler() {
            @Override
            public Expression getTenantId() {
                return new LongValue(TenantContext.require());
            }

            @Override
            public boolean ignoreTable(String tableName) {
                return TENANT_FREE_TABLES.contains(tableName);
            }
        }));
        interceptor.addInnerInterceptor(new DataPermissionInterceptor(new ScopeDataPermissionHandler()));
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.POSTGRE_SQL));
        return interceptor;
    }

    /** 全局注册 UUID 与 uuid 列的互转（推送记录的编号，V0.7-B）。 */
    @Bean
    ConfigurationCustomizer uuidTypeHandlerCustomizer() {
        return configuration -> configuration.getTypeHandlerRegistry().register(UUID.class, new UuidTypeHandler());
    }
}
