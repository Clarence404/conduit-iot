package dev.conduit.server.report;

import lombok.Data;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/**
 * 报表计划的用户收件人（表 report_schedule_recipient，V29，V0.6-C spec 7.1），受租户拦截器过滤（查询与删除追加
 * 当前租户条件）。{@code app_user} 没有租户组合键，收件人与计划同租户由应用保证：写入前一律按当前租户查出用户 id。
 * 计划删除时级联删除；用户删除时级联删除。
 */
@Mapper
public interface ReportScheduleRecipientMapper {

    /** 一个收件人：所属计划与用户名、显示名。 */
    @Data
    class RecipientRow {
        private Long scheduleId;
        private Long userId;
        private String username;
        private String displayName;
    }

    /**
     * 批量写入收件人（tenant_id 显式写入，取当前租户，租户拦截器不改写）。
     *
     * @param userIds 已按当前租户校验过的用户 id，非空
     */
    @Insert("""
            <script>
            insert into report_schedule_recipient (tenant_id, schedule_id, user_id) values
            <foreach collection="userIds" item="u" separator=",">(#{tenantId}, #{scheduleId}, #{u})</foreach>
            </script>
            """)
    int insertAll(@Param("tenantId") long tenantId, @Param("scheduleId") long scheduleId,
                  @Param("userIds") Collection<Long> userIds);

    /** 删除计划的全部收件人（修改时整体替换）。 */
    @Delete("delete from report_schedule_recipient where schedule_id = #{scheduleId}")
    int deleteBySchedule(@Param("scheduleId") long scheduleId);

    /**
     * 一组计划的收件人（一次查询），按计划、用户名排序。
     *
     * @param scheduleIds 非空
     */
    @Select("""
            <script>
            select r.schedule_id, r.user_id, u.username, u.display_name
              from report_schedule_recipient r
              join app_user u on u.id = r.user_id
             where r.schedule_id in
            <foreach collection="scheduleIds" item="id" open="(" separator="," close=")">#{id}</foreach>
             order by r.schedule_id, u.username
            </script>
            """)
    List<RecipientRow> selectBySchedules(@Param("scheduleIds") Collection<Long> scheduleIds);
}
