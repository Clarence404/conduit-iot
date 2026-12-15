package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 系统模式下跨租户查询各租户规则的变更戳（规则缓存专用，须经
 * {@code TenantContext.callAsSystemQuietly("alarm-rule-cache", …)} 调用）。只读聚合值，不取规则内容：
 * 内容在发现变化后由缓存以该租户身份整体重载。
 */
@Mapper
public interface AlarmRuleCacheMapper {

    /**
     * 一个租户的规则变更戳：规则条数、版本和与最大更新时间（微秒）。任何新增、删除、修改（每次修改 version 加一并更新
     * updated_at）都会改变其中至少一项。没有规则的租户不出现。
     */
    record TenantStamp(long tenantId, long ruleCount, long versionSum, long maxUpdatedMicros) {
    }

    /** 全部有规则的租户的变更戳。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select tenant_id,
                   count(*) as rule_count,
                   coalesce(sum(version), 0)::bigint as version_sum,
                   (extract(epoch from max(updated_at)) * 1000000)::bigint as max_updated_micros
              from alarm_rule
             group by tenant_id
            """)
    List<TenantStamp> stamps();
}
