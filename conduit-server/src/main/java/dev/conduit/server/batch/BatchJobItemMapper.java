package dev.conduit.server.batch;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 设备执行记录的 MyBatis-Plus Mapper，受租户拦截器过滤。接口调用方须先经可见性检查拿到任务 id；
 * 执行器在任务的租户上下文中调用，改写语句一律带源状态条件，并且须在同一事务中先经
 * {@link BatchJobMapper#guard} 锁定任务行（锁顺序：任务行先于设备记录）。
 */
@Mapper
public interface BatchJobItemMapper extends BaseMapper<BatchJobItem> {

    /** 一次批量插入的最大行数：每行 5 个参数，1000 行远低于 PostgreSQL 的 65535 个绑定参数上限。 */
    int INSERT_CHUNK = 1000;

    /**
     * 多行 VALUES 批量插入（状态 PENDING）。调用方按 {@link #INSERT_CHUNK} 分块，并保证在同一事务中。
     */
    @Insert("""
            <script>
            insert into batch_job_item (job_id, tenant_id, device_id, device_key, seq, state)
            values
            <foreach collection="items" item="it" separator=",">
              (#{it.jobId}, #{it.tenantId}, #{it.deviceId}, #{it.deviceKey}, #{it.seq}, 'PENDING')
            </foreach>
            </script>
            """)
    int insertPending(@Param("items") List<BatchJobItem> items);

    /**
     * 把任务中仍为 PENDING 的设备记为 SKIPPED(reason)。返回实际改动的行数，调用方在同一事务中以此调整任务计数。
     * 条件 UPDATE：与执行器的认领（PENDING → RUNNING）互斥，同一台设备只会被其中一方改写。
     */
    @Update("""
            update batch_job_item set state = 'SKIPPED', reason = #{reason}, finished_at = #{now}
             where job_id = #{jobId} and state = 'PENDING'
            """)
    int skipPending(@Param("jobId") long jobId, @Param("reason") String reason, @Param("now") OffsetDateTime now);

    /**
     * 取到期可开始的待执行设备：PENDING 且 next_attempt_at 为空或已到。顺序：从未推后过的（next_attempt_at 为空，含宕机补回
     * 置回的）在前、按 seq；推后重试的在后、按到期先后再按 seq。这样大量离线重试不会因 seq 更小而一直排在从未尝试过的设备
     * 前面；重试之间按到期先后轮转，每台都会被再次检查。
     */
    @Select("""
            select * from batch_job_item
             where job_id = #{jobId} and state = 'PENDING' and (next_attempt_at is null or next_attempt_at <= #{now})
             order by (next_attempt_at is not null), next_attempt_at, seq
             limit #{limit}
            """)
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    List<BatchJobItem> selectDue(@Param("jobId") long jobId, @Param("now") OffsetDateTime now, @Param("limit") int limit);

    /** 「等上线」且尚未结束的设备数（RUNNING 且 waiting_online）：界面在灰度暂停时提示首批中有多少台离线。 */
    @Select("select count(*) from batch_job_item where job_id = #{jobId} and state = 'RUNNING' and waiting_online")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    int countWaitingOnline(@Param("jobId") long jobId);

    /** 在途设备数：已下发、设备在线、等结果（RUNNING 且不是「等上线」，含尚未回写 ref_id 的）。 */
    @Select("select count(*) from batch_job_item where job_id = #{jobId} and state = 'RUNNING' and not waiting_online")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    int countInFlight(@Param("jobId") long jobId);

    /**
     * 需要推进结果的设备（按 id 游标分页，到头回绕）：RUNNING 且已有 ref_id；{@code rewritable} 为 true 时另含
     * 可被改写的 UNKNOWN（带 ref_id、不是跟踪期收口产生的 NO_RESULT；{@code onlyReason} 非空时原因还须等于它，
     * 见 {@link BatchJobType#rewritableUnknownReason()}）。
     */
    @Select("""
            select * from batch_job_item
             where job_id = #{jobId} and id > #{afterId} and ref_id is not null
               and (state = 'RUNNING' or (#{rewritable} = true and state = 'UNKNOWN' and reason is distinct from 'NO_RESULT'
                    and (cast(#{onlyReason,jdbcType=VARCHAR} as varchar) is null
                         or reason = cast(#{onlyReason,jdbcType=VARCHAR} as varchar))))
             order by id
             limit #{limit}
            """)
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    List<BatchJobItem> selectTracked(@Param("jobId") long jobId, @Param("afterId") long afterId,
                                     @Param("rewritable") boolean rewritable, @Param("onlyReason") String onlyReason,
                                     @Param("limit") int limit);

    /**
     * 可被改写的 UNKNOWN 设备数（INVOKE_SERVICE、UPGRADE_FIRMWARE 跟踪期内决定是否继续持有任务）。
     * {@code onlyReason} 同 {@link #selectTracked}。
     */
    @Select("""
            select count(*) from batch_job_item
             where job_id = #{jobId} and state = 'UNKNOWN' and ref_id is not null and reason is distinct from 'NO_RESULT'
               and (cast(#{onlyReason,jdbcType=VARCHAR} as varchar) is null
                    or reason = cast(#{onlyReason,jdbcType=VARCHAR} as varchar))
            """)
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    int countRewritable(@Param("jobId") long jobId, @Param("onlyReason") String onlyReason);

    /** 认领后、回写 ref_id 前疑似宕机的设备：RUNNING、无 ref_id、started_at 早于 before（spec 5.3）。 */
    @Select("""
            select * from batch_job_item
             where job_id = #{jobId} and state = 'RUNNING' and ref_id is null and started_at < #{before}
             order by seq
             limit #{limit}
            """)
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    List<BatchJobItem> selectStale(@Param("jobId") long jobId, @Param("before") OffsetDateTime before,
                                   @Param("limit") int limit);

    /**
     * 认领一台设备：PENDING → RUNNING（条件 UPDATE，同一设备只会被一个执行者认领）。清空 ref_id 与上次重试原因，尝试次数 +1。
     *
     * @return 1 认领成功；0 表示已不是 PENDING
     */
    @Update("""
            update batch_job_item
               set state = 'RUNNING', started_at = #{now}, attempts = attempts + 1, reason = null, detail = null,
                   ref_id = null, waiting_online = false, next_attempt_at = null
             where id = #{id} and state = 'PENDING'
            """)
    int claim(@Param("id") long id, @Param("now") OffsetDateTime now);

    /** 回写 ref_id（指令 id、影子版本、轮换 id 或升级 id）与是否「等上线」；仅 RUNNING 且尚无 ref_id 时生效。 */
    @Update("""
            update batch_job_item set ref_id = #{refId}, waiting_online = #{waitingOnline}
             where id = #{id} and state = 'RUNNING' and ref_id is null
            """)
    int setRef(@Param("id") long id, @Param("refId") String refId, @Param("waitingOnline") boolean waitingOnline);

    /**
     * RUNNING → PENDING：稍后再试（不在线、未结束指令已满）或宕机恢复判为未下发。reason 记最近一次重试原因
     * （DEVICE_OFFLINE 的设备到期时记为 OFFLINE_UNTIL_DEADLINE），nextAttemptAt 为 null 表示立即可再试。
     */
    @Update("""
            update batch_job_item
               set state = 'PENDING', reason = #{reason,jdbcType=VARCHAR}, started_at = null,
                   next_attempt_at = #{nextAttemptAt,jdbcType=TIMESTAMP_WITH_TIMEZONE}, waiting_online = false
             where id = #{id} and state = 'RUNNING' and ref_id is null
            """)
    int backToPending(@Param("id") long id, @Param("reason") String reason,
                      @Param("nextAttemptAt") OffsetDateTime nextAttemptAt);

    /**
     * 推后仍为 PENDING 的设备（需在线检查类型的离线检查）：记重试原因与下次尝试时刻，不改状态，故不调整任务计数。
     * 条件 {@code state = 'PENDING'}：与认领、取消 / 到期收尾互斥。调用方保证 ids 非空，并在同一事务中先经
     * {@link BatchJobMapper#guard} 锁任务行。
     *
     * @return 实际改动的行数
     */
    @Update("""
            <script>
            update batch_job_item set reason = #{reason}, next_attempt_at = #{nextAttemptAt}
             where job_id = #{jobId} and state = 'PENDING' and id in
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int deferPending(@Param("jobId") long jobId, @Param("ids") List<Long> ids, @Param("reason") String reason,
                     @Param("nextAttemptAt") OffsetDateTime nextAttemptAt);

    /**
     * 改写一台设备的状态：from → to，写原因、说明与结束时刻。条件为源状态（UNKNOWN 改写时另要求不是收口产生的 NO_RESULT）。
     *
     * @return 1 改写成功；0 表示状态已变化
     */
    @Update("""
            update batch_job_item
               set state = #{to}, reason = #{reason,jdbcType=VARCHAR}, detail = #{detail,jdbcType=VARCHAR},
                   finished_at = #{now}
             where id = #{id} and state = #{from}
               and (#{from} <> 'UNKNOWN' or reason is distinct from 'NO_RESULT')
            """)
    int transition(@Param("id") long id, @Param("from") String from, @Param("to") String to,
                   @Param("reason") String reason, @Param("detail") String detail, @Param("now") OffsetDateTime now);

    /** 跟踪期满收口：仍为 RUNNING 的设备一律记 UNKNOWN(reason)。返回改动行数。 */
    @Update("""
            update batch_job_item set state = 'UNKNOWN', reason = #{reason}, finished_at = #{now}
             where job_id = #{jobId} and state = 'RUNNING'
            """)
    int closeRunning(@Param("jobId") long jobId, @Param("reason") String reason, @Param("now") OffsetDateTime now);

    /** 到期时：最近一次因不在线而等待的待执行设备记为 SKIPPED(OFFLINE_UNTIL_DEADLINE)。返回改动行数。 */
    @Update("""
            update batch_job_item set state = 'SKIPPED', reason = 'OFFLINE_UNTIL_DEADLINE', finished_at = #{now}
             where job_id = #{jobId} and state = 'PENDING' and reason = 'DEVICE_OFFLINE'
            """)
    int skipPendingOffline(@Param("jobId") long jobId, @Param("now") OffsetDateTime now);
}
