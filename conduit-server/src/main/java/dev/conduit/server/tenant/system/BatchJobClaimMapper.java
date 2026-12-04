package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 系统模式下跨租户的批量任务认领、续期与保留期清理（BatchJobRunner / BatchRetentionCleaner 专用，
 * 须经 {@code TenantContext.callAsSystemQuietly} 调用）。单个任务的执行在该任务的租户上下文中进行，不在这里。
 * <p>都是单条带条件的语句，多个 server 实例并发执行也安全。租约时间取各实例的应用时钟（由调用方传入），
 * 多台主机须时钟同步（与遥测重放同一前提）。
 * <p>同时豁免数据权限拦截：认领语句的子查询带 {@code for update skip locked}，不经 SQL 解析器改写。
 */
@Mapper
public interface BatchJobClaimMapper {

    /**
     * 本实例持有的一个任务的最小信息。
     *
     * @param id       任务 id
     * @param tenantId 租户 id
     * @param state    任务状态
     * @param rate     每秒台数
     */
    record HeldJob(long id, long tenantId, String state, int rate) {
    }

    /**
     * 认领租约为空或已过期的活跃任务（RUNNING / PAUSED；暂停的任务也要检查截止时间，spec 5.1）。
     * 计入 {@code max-jobs-per-instance}。按 id 顺序；子查询 {@code for update skip locked}：并发认领的实例互相跳过
     * 已被锁定的行，外层条件再核对一次租约，同一任务只会被一个实例认领。
     *
     * @return 认领到的任务数
     */
    @InterceptorIgnore(tenantLine = "true", dataPermission = "true")
    @Update("""
            update batch_job
               set lease_owner = #{owner}, lease_until = #{until}
             where id in (
                   select j.id from batch_job j
                    where (j.lease_until is null or j.lease_until < #{now})
                      and j.state in ('RUNNING', 'PAUSED')
                    order by j.id
                    limit #{limit}
                    for update of j skip locked)
               and (lease_until is null or lease_until < #{now})
            """)
    int claimActive(@Param("owner") String owner, @Param("now") OffsetDateTime now,
                    @Param("until") OffsetDateTime until, @Param("limit") int limit);

    /**
     * 认领租约为空或已过期、只需跟踪的终态任务（spec 5.1）：仍有 PENDING 设备（取消 / 到期后待收尾）、仍有 RUNNING 设备
     * （继续推进结果，跟踪期满时收口），或在跟踪期内仍有可被改写的 UNKNOWN 设备（INVOKE_SERVICE 中来自指令暂定终态、
     * 带 ref_id、不是收口产生的；UPGRADE_FIRMWARE 中原因为 TIMED_OUT 的，即升级结果未知、之后可被目标版本改写为成功）。计入单独的 {@code max-tracking-jobs-per-instance}，不占活跃任务名额；
     * 执行器先认领活跃任务再认领这一类（活跃优先）。并发安全同 {@link #claimActive}。
     *
     * @return 认领到的任务数
     */
    @InterceptorIgnore(tenantLine = "true", dataPermission = "true")
    @Update("""
            update batch_job
               set lease_owner = #{owner}, lease_until = #{until}
             where id in (
                   select j.id from batch_job j
                    where (j.lease_until is null or j.lease_until < #{now})
                      and j.state in ('COMPLETED', 'CANCELLED', 'EXPIRED')
                      and (j.pending_count > 0 or j.running_count > 0
                           or (j.type = 'INVOKE_SERVICE' and j.tracking_until > #{now}
                               and exists (select 1 from batch_job_item i
                                            where i.job_id = j.id and i.state = 'UNKNOWN'
                                              and i.ref_id is not null and i.reason is distinct from 'NO_RESULT'))
                           or (j.type = 'UPGRADE_FIRMWARE' and j.tracking_until > #{now}
                               and exists (select 1 from batch_job_item i
                                            where i.job_id = j.id and i.state = 'UNKNOWN'
                                              and i.ref_id is not null and i.reason = 'TIMED_OUT')))
                    order by j.id
                    limit #{limit}
                    for update of j skip locked)
               and (lease_until is null or lease_until < #{now})
            """)
    int claimTracking(@Param("owner") String owner, @Param("now") OffsetDateTime now,
                      @Param("until") OffsetDateTime until, @Param("limit") int limit);

    /** 由 owner 持有且租约未过期的全部任务（认领后读取，与本地已持有的集合比较得出新认领的任务）。 */
    @InterceptorIgnore(tenantLine = "true", dataPermission = "true")
    @Select("""
            select id, tenant_id as tenantId, state, rate from batch_job
             where lease_owner = #{owner} and lease_until > #{now}
             order by id
            """)
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    List<HeldJob> heldBy(@Param("owner") String owner, @Param("now") OffsetDateTime now);

    /**
     * 持有者续期。条件为「仍是持有者且租约未过期」：已过期则不续期，交还给认领（可能被他人接手，也可能本实例重新认领）。
     *
     * @return 1 续期成功；0 表示已失去租约或任务已不存在（如随产品删除）
     */
    @InterceptorIgnore(tenantLine = "true", dataPermission = "true")
    @Update("""
            update batch_job set lease_until = #{until}
             where id = #{id} and lease_owner = #{owner} and lease_until > #{now}
            """)
    int renew(@Param("id") long id, @Param("owner") String owner, @Param("now") OffsetDateTime now,
              @Param("until") OffsetDateTime until);

    /**
     * 保留期清理：删除 finished_at 早于 cutoff 的终态任务，设备执行记录随外键级联删除。
     *
     * @return 删除的任务数
     */
    @InterceptorIgnore(tenantLine = "true", dataPermission = "true")
    @Delete("""
            delete from batch_job
             where state in ('COMPLETED', 'CANCELLED', 'EXPIRED') and finished_at < #{cutoff}
            """)
    int purgeFinishedBefore(@Param("cutoff") OffsetDateTime cutoff);
}
