package dev.conduit.server.dashboard;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Constants;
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

    /**
     * 列表摘要分页：不读 {@code layout} 列（每个最大 256 KiB），组件数在 SQL 中算出放进 {@code widgetCount}；
     * 条件与排序取自 wrapper（含按范围限制的条件），租户条件由拦截器追加。
     */
    @Select("select id, tenant_id, scope_project_id, scope_site_id, name, description, version, created_by_name, "
            + "updated_by_name, created_at, updated_at, "
            + "coalesce(jsonb_array_length(layout -> 'widgets'), 0) as widget_count "
            + "from dashboard ${ew.customSqlSegment}")
    IPage<Dashboard> selectSummaryPage(IPage<Dashboard> page, @Param(Constants.WRAPPER) Wrapper<Dashboard> wrapper);

    /** 当前租户的仪表盘总数（创建与复制时在租户行锁内检查上限）。 */
    @Select("select count(*) from dashboard")
    long countAll();
}
