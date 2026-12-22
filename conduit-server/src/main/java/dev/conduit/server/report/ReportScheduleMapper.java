package dev.conduit.server.report;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 报表计划的 MyBatis-Plus Mapper，受租户拦截器过滤（只见当前租户的计划；跨租户的认领与入队在 tenant.system）。
 * 计数方法供删除项目 / 站点前的引用检查（409 {@code SCOPE_IN_USE}）。
 */
@Mapper
public interface ReportScheduleMapper extends BaseMapper<ReportSchedule> {

    /** 当前租户以该项目为范围的计划数。 */
    @Select("select count(*) from report_schedule where scope_project_id = #{projectId}")
    long countByProject(@Param("projectId") long projectId);

    /** 当前租户以该站点为范围的计划数。 */
    @Select("select count(*) from report_schedule where scope_site_id = #{siteId}")
    long countBySite(@Param("siteId") long siteId);

    /** 在事务中锁定租户行，串行化同一租户的计划创建（先锁再计数）；租户不存在返回 null。 */
    @Select("select id from tenant where id = #{tenantId} for update")
    Long lockTenant(@Param("tenantId") long tenantId);
}
