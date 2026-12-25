package dev.conduit.server.webhook;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 事件推送的 Mapper，受租户拦截器过滤（跨租户的认领与清理在 {@code tenant.system.WebhookDispatchMapper}）。 */
@Mapper
public interface WebhookMapper extends BaseMapper<Webhook> {

    /** 当前租户以该项目为范围的推送数。 */
    @Select("select count(*) from webhook where scope_project_id = #{projectId}")
    long countByProject(@Param("projectId") long projectId);

    /** 当前租户以该站点为范围的推送数。 */
    @Select("select count(*) from webhook where scope_site_id = #{siteId}")
    long countBySite(@Param("siteId") long siteId);
}
