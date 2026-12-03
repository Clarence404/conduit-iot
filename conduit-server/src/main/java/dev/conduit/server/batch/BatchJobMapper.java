package dev.conduit.server.batch;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;

/**
 * 批量任务的 MyBatis-Plus Mapper，受租户拦截器过滤（只见当前租户的任务）。batch_job 没有现成的项目 / 站点范围拦截，
 * 可见性由调用方按 {@code scope_project_id} / {@code scope_site_id} 显式过滤（见 {@link BatchJobService}）。
 * <p>控制操作都是带源状态条件的单条 UPDATE：返回 0 表示状态已不允许该操作（或任务不存在），由调用方返回 409。
 * 执行器的跨租户扫描与认领不在此处，放 {@code tenant.system} 包（Task 3）。
 */
@Mapper
public interface BatchJobMapper extends BaseMapper<BatchJob> {

    /** 人工暂停：仅 RUNNING → PAUSED(MANUAL)。 */
    @Update("""
            update batch_job set state = 'PAUSED', pause_reason = 'MANUAL', updated_at = #{now}
             where id = #{id} and state = 'RUNNING'
            """)
    int pause(@Param("id") long id, @Param("now") OffsetDateTime now);

    /**
     * 继续：仅 PAUSED → RUNNING。清暂停原因，执行身份改为继续者，记继续人与时刻，
     * 并把失败率基线设为当前计数（此后失败率只统计新结束的设备，spec 6.3）。
     */
    @Update("""
            update batch_job
               set state = 'RUNNING', pause_reason = null,
                   run_as_user_id = #{userId}, impersonated = #{impersonated},
                   resumed_by = #{userId}, resumed_by_name = #{username}, resumed_at = #{now},
                   threshold_base_succeeded = succeeded_count,
                   threshold_base_failed = failed_count,
                   threshold_base_unknown = unknown_count,
                   updated_at = #{now}
             where id = #{id} and state = 'PAUSED'
            """)
    int resume(@Param("id") long id, @Param("userId") long userId, @Param("username") String username,
               @Param("impersonated") boolean impersonated, @Param("now") OffsetDateTime now);

    /**
     * 取消且没有存活执行者（租约为空或在 {@code now} 之前已到期）：RUNNING / PAUSED → CANCELLED。
     * 返回 1 时由调用方在同一事务中收尾未开始的设备；返回 0 表示状态不允许或有执行者，调用方改用 {@link #cancel}。
     */
    @Update("""
            update batch_job set state = 'CANCELLED', pause_reason = null, finished_at = #{now}, updated_at = #{now}
             where id = #{id} and state in ('RUNNING', 'PAUSED')
               and (lease_until is null or lease_until <= #{now})
            """)
    int cancelUnleased(@Param("id") long id, @Param("now") OffsetDateTime now);

    /** 取消（有存活执行者）：只改状态，未开始设备由执行者在下一轮读到后收尾。 */
    @Update("""
            update batch_job set state = 'CANCELLED', pause_reason = null, finished_at = #{now}, updated_at = #{now}
             where id = #{id} and state in ('RUNNING', 'PAUSED')
            """)
    int cancel(@Param("id") long id, @Param("now") OffsetDateTime now);

    /** 把 {@code n} 台设备从「待执行」计入「跳过」；n 取同一事务中设备记录 UPDATE 的实际行数。 */
    @Update("""
            update batch_job set pending_count = pending_count - #{n}, skipped_count = skipped_count + #{n},
                   updated_at = #{now}
             where id = #{id}
            """)
    int movePendingToSkipped(@Param("id") long id, @Param("n") int n, @Param("now") OffsetDateTime now);
}
