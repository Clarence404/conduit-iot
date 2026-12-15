package dev.conduit.server.dashboard;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 仪表盘的 MyBatis-Plus Mapper，受租户拦截器过滤（只见当前租户的仪表盘；不得放入 tenant.system、不得加豁免注解，
 * 架构测试守护）。计数方法供上限检查（每租户 50 个）与删除项目 / 站点前的引用检查（409 {@code SCOPE_IN_USE}）。
 */
@Mapper
public interface DashboardMapper extends BaseMapper<Dashboard> {

    /** 当前租户以该项目为范围的仪表盘数。 */
    @Select("select count(*) from dashboard where scope_project_id = #{projectId}")
    long countByProject(@Param("projectId") long projectId);

    /** 当前租户以该站点为范围的仪表盘数。 */
    @Select("select count(*) from dashboard where scope_site_id = #{siteId}")
    long countBySite(@Param("siteId") long siteId);

    /** 当前租户的仪表盘总数（创建与复制时在租户行锁内检查上限）。 */
    @Select("select count(*) from dashboard")
    long countAll();
}
