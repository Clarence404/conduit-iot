package dev.conduit.server.report;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import dev.conduit.server.alarm.StringListArrayTypeHandler;
import dev.conduit.server.command.JsonNodeTypeHandler;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;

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
    @Select("select id from tenant where id = #{tenantId} for no key update")
    Long lockTenant(@Param("tenantId") long tenantId);

    /** 当前租户的计划总数（创建时在租户行锁内检查上限）。 */
    @Select("select count(*) from report_schedule")
    long countAll();

    /** 数据库当前时刻：计划的到期判断与入队一律按数据库时钟（与 {@code ReportScheduler} 一致）。 */
    @Select("select now()")
    Instant dbNow();

    /**
     * 锁住当前租户的一个计划行（{@code for update}），修改、启停时在同一事务内先锁再读旧值、补入队并写回。
     *
     * @return 计划；不存在或属于其他租户为 null
     */
    @Select("select * from report_schedule where id = #{id} for update")
    @Results(id = "lockedSchedule", value = {
            @Result(column = "params", property = "params", typeHandler = JsonNodeTypeHandler.class),
            @Result(column = "extra_emails", property = "extraEmails", typeHandler = StringListArrayTypeHandler.class)
    })
    ReportSchedule lockById(@Param("id") long id);

    /**
     * 修改（整体替换）：显式 SET 每一列（含 null，实体缺省更新策略会跳过 null，范围列、说明、星期、下次运行时刻、
     * 停用原因就清不掉），{@code version + 1}，条件 {@code id = ? and version = ?}。
     *
     * @return 1 = 已更新；0 = 版本不符或已删除
     */
    @Update("""
            update report_schedule
               set scope_project_id = #{s.scopeProjectId,jdbcType=BIGINT},
                   scope_site_id = #{s.scopeSiteId,jdbcType=BIGINT},
                   name = #{s.name},
                   description = #{s.description,jdbcType=VARCHAR},
                   params = #{s.params,typeHandler=dev.conduit.server.command.JsonNodeTypeHandler},
                   frequency = #{s.frequency},
                   weekday = #{s.weekday,jdbcType=INTEGER},
                   send_time = #{s.sendTime},
                   timezone = #{s.timezone},
                   extra_emails = #{s.extraEmails,typeHandler=dev.conduit.server.alarm.StringListArrayTypeHandler},
                   enabled = #{s.enabled},
                   disabled_reason = #{s.disabledReason,jdbcType=VARCHAR},
                   next_run_at = #{s.nextRunAt,jdbcType=TIMESTAMP_WITH_TIMEZONE},
                   owner_user_id = #{s.ownerUserId,jdbcType=BIGINT},
                   owner_impersonated = #{s.ownerImpersonated},
                   owner_name = #{s.ownerName,jdbcType=VARCHAR},
                   updated_by_name = #{s.updatedByName},
                   version = version + 1,
                   updated_at = now()
             where id = #{s.id} and version = #{expectedVersion}
            """)
    int updateAll(@Param("s") ReportSchedule s, @Param("expectedVersion") int expectedVersion);

    /**
     * 启用：写下次运行时刻、清除停用原因，负责人改为启用者（代入时为平台管理员，{@code ownerImpersonated = true}），
     * {@code version + 1}。
     */
    @Update("""
            update report_schedule
               set enabled = true, disabled_reason = null, next_run_at = #{nextRunAt},
                   owner_user_id = #{ownerUserId}, owner_impersonated = #{impersonated}, owner_name = #{ownerName},
                   updated_by_name = #{operator}, version = version + 1, updated_at = now()
             where id = #{id}
            """)
    int enable(@Param("id") long id, @Param("nextRunAt") Instant nextRunAt, @Param("ownerUserId") long ownerUserId,
               @Param("impersonated") boolean impersonated, @Param("ownerName") String ownerName,
               @Param("operator") String operator);

    /** 人工停用：{@code next_run_at} 与停用原因置空（人工停用没有原因），{@code version + 1}；负责人不变。 */
    @Update("""
            update report_schedule
               set enabled = false, disabled_reason = null, next_run_at = null,
                   updated_by_name = #{operator}, version = version + 1, updated_at = now()
             where id = #{id}
            """)
    int disable(@Param("id") long id, @Param("operator") String operator);

    /**
     * 自动停用（V0.6-C spec 6.2，生成前复核不通过）：{@code enabled = false}、{@code next_run_at = null}（显式 SET，满足
     * {@code ck_report_schedule_enabled}）、写停用原因、{@code version + 1}；负责人不变。已停用的计划（如对停用计划立即运行）
     * 同样写上原因，界面据此提示。
     *
     * <p>只在负责人仍是复核时读到的那位时更新（{@code owner_user_id is not distinct from #{checkedOwnerId}}）：复核与写回之间
     * 他人启用或编辑保存（负责人改为他）时 0 行、不撤销他的启用。
     *
     * @param checkedOwnerId 复核时的负责人 id（可为 null）
     * @return 1 = 已更新；0 = 计划已删除或负责人已变
     */
    @Update("""
            update report_schedule
               set enabled = false, next_run_at = null, disabled_reason = #{reason}, version = version + 1,
                   updated_at = now()
             where id = #{id} and owner_user_id is not distinct from #{checkedOwnerId}
            """)
    int autoDisable(@Param("id") long id, @Param("reason") String reason, @Param("checkedOwnerId") Long checkedOwnerId);
}
