package dev.conduit.server.replay;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;

/**
 * 遥测重放任务表的 Mapper。表是平台级的（在 MybatisPlusConfig.TENANT_FREE_TABLES 中），不受租户拦截器过滤，
 * 无需绑定租户也无需系统模式。所有状态改写都是单条带条件的语句，多个 server 实例并发执行也安全。
 * 不用 {@code RETURNING} 经查询路径取回整行：授权范围拦截器在查询路径上不支持 INSERT / UPDATE，
 * 而豁免注解只允许出现在 tenant.system 包；因此写语句只返回行数（插入取自增 id），整行由随后的查询读取。
 */
@Mapper
public interface ReplayJobMapper {

    /**
     * 插入一条 RUNNING 任务（取 job 的 fromMs / toMs / createdBy / startedAt），成功时把自增 id 回填到 job.id。
     * 已有 RUNNING 任务时部分唯一索引冲突，{@code on conflict do nothing} 使其不插入。
     *
     * @return 插入行数：1 成功，0 表示已有 RUNNING 任务
     */
    @Insert("""
            insert into telemetry_replay_job (from_ms, to_ms, state, created_by, started_at)
            values (#{fromMs}, #{toMs}, 'RUNNING', #{createdBy,jdbcType=VARCHAR},
                    #{startedAt,jdbcType=TIMESTAMP_WITH_TIMEZONE})
            on conflict do nothing
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insertRunning(ReplayJob job);

    /** 按 id 读取任务，不存在时为 null。 */
    @Select("select * from telemetry_replay_job where id = #{id}")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    ReplayJob selectById(@Param("id") long id);

    /** 最近一次提交的任务（id 最大），没有时为 null。 */
    @Select("select * from telemetry_replay_job order by id desc limit 1")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    ReplayJob latest();

    /** 给 RUNNING 任务置取消标志，返回改动行数。 */
    @Update("update telemetry_replay_job set cancel_requested = true where state = 'RUNNING'")
    int requestCancel();

    /**
     * 认领「RUNNING 且租约为空或已过期」的任务。并发认领时后到者等行锁释放后重新判定条件，不再匹配，因此恰好一个成功。
     *
     * @return 改动行数：1 表示认领成功（同一时刻最多一条 RUNNING），0 表示没有可认领的任务
     */
    @Update("""
            update telemetry_replay_job
               set lease_owner = #{owner}, lease_until = #{until,jdbcType=TIMESTAMP_WITH_TIMEZONE}
             where state = 'RUNNING' and (lease_until is null or lease_until < #{now,jdbcType=TIMESTAMP_WITH_TIMEZONE})
            """)
    int claim(@Param("owner") String owner, @Param("now") OffsetDateTime now, @Param("until") OffsetDateTime until);

    /**
     * 由 owner 持有的 RUNNING 任务（认领成功后读取整行）。租约刚续上、只有持有者能收尾，认领与读取之间不会被他人改走。
     *
     * @return 任务；不存在时为 null
     */
    @Select("select * from telemetry_replay_job where state = 'RUNNING' and lease_owner = #{owner}")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    ReplayJob selectRunningOwnedBy(@Param("owner") String owner);

    /** 持有者续期租约，返回改动行数（0 表示已不是持有者或任务已结束）。 */
    @Update("""
            update telemetry_replay_job set lease_until = #{until,jdbcType=TIMESTAMP_WITH_TIMEZONE}
             where id = #{id} and lease_owner = #{owner} and state = 'RUNNING'
            """)
    int renew(@Param("id") long id, @Param("owner") String owner, @Param("until") OffsetDateTime until);

    /**
     * 持有者写回全部流的断点（jsonb 整体覆盖）并累加四项计数，返回改动行数（0 表示已失去租约或任务已结束）。
     * 旧的 cursor_id 不再改写：旧任务的断点已在认领时并入 cursors。
     */
    @Update("""
            update telemetry_replay_job
               set cursors = cast(#{cursors} as jsonb), scanned = scanned + #{scanned}, written = written + #{written},
                   skipped = skipped + #{skipped}, rejected = rejected + #{rejected}
             where id = #{id} and lease_owner = #{owner} and state = 'RUNNING'
            """)
    int saveProgress(@Param("id") long id, @Param("owner") String owner, @Param("cursors") String cursors,
                     @Param("scanned") long scanned, @Param("written") long written,
                     @Param("skipped") long skipped, @Param("rejected") long rejected);

    /** 持有者把任务置为终态并清空租约到期时间（保留 lease_owner 以便排查），返回改动行数。 */
    @Update("""
            update telemetry_replay_job
               set state = #{state}, error = #{error,jdbcType=VARCHAR},
                   finished_at = #{now,jdbcType=TIMESTAMP_WITH_TIMEZONE}, lease_until = null
             where id = #{id} and lease_owner = #{owner} and state = 'RUNNING'
            """)
    int finish(@Param("id") long id, @Param("owner") String owner, @Param("state") String state,
               @Param("error") String error, @Param("now") OffsetDateTime now);

    /** 任务是否已请求取消；记录不存在时为 null。 */
    @Select("select cancel_requested from telemetry_replay_job where id = #{id}")
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    Boolean isCancelRequested(@Param("id") long id);
}
