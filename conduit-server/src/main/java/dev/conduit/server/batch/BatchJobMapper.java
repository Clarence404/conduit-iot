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
 * 执行器的跨租户扫描与认领不在此处，放 {@code tenant.system} 包（{@code BatchJobClaimMapper}）。
 * <p><b>执行器的写入</b>（以 {@code byOwner} / {@code guard} 等命名的方法）一律以「{@code lease_owner} 是本实例且租约未过期」为条件，
 * 失去租约（含被他人接手、被接口在无执行者时取消）后写入一律不生效。同一事务中先改写任务行（取得行锁）再改设备记录，
 * 与接口的取消（{@code cancelUnleased} 先锁任务行再改设备）锁顺序一致，不会死锁。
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
     * 继续：仅 PAUSED → RUNNING，且暂停原因不是 PACKAGE_DELETED（固件包已删除的任务无法继续，V0.4-C 终审修复）。
     * 清暂停原因，执行身份改为继续者，记继续人与时刻，并把失败率基线设为当前计数（此后失败率只统计新结束的设备，spec 6.3）。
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
             where id = #{id} and state = 'PAUSED' and pause_reason is distinct from 'PACKAGE_DELETED'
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

    /**
     * 执行器在同一事务中改写设备记录前先锁定任务行：仅当本实例仍持有未过期的租约时成功。
     *
     * @return 1 成功（任务行已锁定）；0 表示已失去租约或任务已不存在，调用方应回滚并停止该任务
     */
    @Update("""
            update batch_job set updated_at = #{now}
             where id = #{id} and lease_owner = #{owner} and lease_until > #{now}
            """)
    int guard(@Param("id") long id, @Param("owner") String owner, @Param("now") OffsetDateTime now);

    /** 同 {@link #guard}，另要求任务仍为 RUNNING：开始新设备前用，暂停 / 取消 / 到期之后不再开始任何设备。 */
    @Update("""
            update batch_job set updated_at = #{now}
             where id = #{id} and lease_owner = #{owner} and lease_until > #{now} and state = 'RUNNING'
            """)
    int guardRunning(@Param("id") long id, @Param("owner") String owner, @Param("now") OffsetDateTime now);

    /**
     * 按设备记录的实际改动相对调整计数（各项为增量，可为负）。调用方须已在同一事务中经 {@link #guard} 锁定任务行。
     */
    @Update("""
            update batch_job
               set pending_count = pending_count + #{d.pending}, running_count = running_count + #{d.running},
                   succeeded_count = succeeded_count + #{d.succeeded}, failed_count = failed_count + #{d.failed},
                   skipped_count = skipped_count + #{d.skipped}, unknown_count = unknown_count + #{d.unknown},
                   updated_at = #{now}
             where id = #{id}
            """)
    int adjust(@Param("id") long id, @Param("d") BatchCounts d, @Param("now") OffsetDateTime now);

    /** 执行器暂停（CANARY / THRESHOLD / PERMISSION）：仅 RUNNING 且本实例持有租约。 */
    @Update("""
            update batch_job set state = 'PAUSED', pause_reason = #{reason}, updated_at = #{now}
             where id = #{id} and lease_owner = #{owner} and lease_until > #{now} and state = 'RUNNING'
            """)
    int pauseByOwner(@Param("id") long id, @Param("owner") String owner, @Param("reason") String reason,
                     @Param("now") OffsetDateTime now);

    /** 到期：RUNNING / PAUSED → EXPIRED（清暂停原因、记结束时刻），本实例持有租约时才生效。 */
    @Update("""
            update batch_job set state = 'EXPIRED', pause_reason = null, finished_at = #{now}, updated_at = #{now}
             where id = #{id} and lease_owner = #{owner} and lease_until > #{now} and state in ('RUNNING', 'PAUSED')
            """)
    int expireByOwner(@Param("id") long id, @Param("owner") String owner, @Param("now") OffsetDateTime now);

    /** 完成：RUNNING 且已没有待执行设备 → COMPLETED，本实例持有租约时才生效。 */
    @Update("""
            update batch_job set state = 'COMPLETED', finished_at = #{now}, updated_at = #{now}
             where id = #{id} and lease_owner = #{owner} and lease_until > #{now} and state = 'RUNNING'
               and pending_count = 0
            """)
    int completeByOwner(@Param("id") long id, @Param("owner") String owner, @Param("now") OffsetDateTime now);

    /** 释放租约（终态任务的结果跟踪已收口，不再需要执行者）。 */
    @Update("""
            update batch_job set lease_owner = null, lease_until = null
             where id = #{id} and lease_owner = #{owner}
            """)
    int release(@Param("id") long id, @Param("owner") String owner);
}
