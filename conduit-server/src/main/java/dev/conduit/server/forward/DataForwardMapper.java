package dev.conduit.server.forward;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 数据转发的 Mapper，受租户拦截器过滤（跨租户的认领与清理在 {@code tenant.system.ForwardDispatchMapper}）。 */
@Mapper
public interface DataForwardMapper extends BaseMapper<DataForward> {

    /** 当前租户以该项目为范围的转发数。 */
    @Select("select count(*) from data_forward where scope_project_id = #{projectId}")
    long countByProject(@Param("projectId") long projectId);

    /** 当前租户以该站点为范围的转发数。 */
    @Select("select count(*) from data_forward where scope_site_id = #{siteId}")
    long countBySite(@Param("siteId") long siteId);
}
