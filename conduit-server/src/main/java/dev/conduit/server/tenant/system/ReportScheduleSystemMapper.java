package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import dev.conduit.server.alarm.StringListArrayTypeHandler;
import dev.conduit.server.command.JsonNodeTypeHandler;
import dev.conduit.server.report.ReportDefinition;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import dev.conduit.server.report.ReportRun;
import dev.conduit.server.report.ReportRunMapper;
import dev.conduit.server.report.ReportSchedule;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;

/**
 * 系统模式下跨租户的报表计划入队与运行记录保留期清理（{@code ReportScheduler} 专用，须经
 * {@code TenantContext.callAsSystemQuietly("report-schedule", …)} 调用，V0.6-C spec 5.2、5.6）。
 * 入队的锁定、插入与推进须在同一个事务里：{@link #lockDue} 以 {@code for update skip locked} 锁住到期的计划行，
 * 多个 server 实例同时扫描时各自拿不同的行；同一周期被先后处理时，由唯一索引 {@code uk_report_run_scheduled}
 * 与 {@code on conflict do nothing} 保证只有一条定时运行。到期判断用数据库 {@code now()}。
 * <p>运行的生成认领（{@link #claimGeneration}）与发送认领（{@link #claimSend}，spec 5.3）同样在这里：按<b>应用时钟</b>判断到期，
 * 认领语句单独提交。
 */
@Mapper
public interface ReportScheduleSystemMapper {

    /**
     * 到期计划：计划行加租户状态与范围对象的编码、名称（join 得到）。
     * 范围类型由 {@code scopeProjectId} / {@code scopeSiteId} 推出（都空 = 全租户）。
     */
    @Data
    @EqualsAndHashCode(callSuper = true)
    class DueSchedule extends ReportSchedule {
        /** 计划所属租户是否为 ACTIVE。 */
        private boolean tenantActive;
        /** 范围项目 / 站点的编码；全租户为 null。 */
        private String scopeCode;
        /** 范围项目 / 站点的名称；全租户为 null。 */
        private String scopeName;

        /** 入队时的范围快照。 */
        public ScopeSnapshot getScope() {
            if (getScopeSiteId() != null) {
                return new ScopeSnapshot(ReportDefinition.SCOPE_SITE, getScopeSiteId(), scopeCode, scopeName);
            }
            if (getScopeProjectId() != null) {
                return new ScopeSnapshot(ReportDefinition.SCOPE_PROJECT, getScopeProjectId(), scopeCode, scopeName);
            }
            return ScopeSnapshot.tenant();
        }
    }

    /** 数据库当前时刻（事务内为事务开始时刻，与 {@link #lockDue} 的到期判断一致）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select now()")
    Instant dbNow();

    /**
     * 锁定到期的启用计划（{@code enabled and next_run_at <= now()}），按 next_run_at 升序最多 limit 条，
     * {@code for update of s skip locked}：被其他实例锁住的行跳过、不等待。须在事务内调用，锁持有到事务结束。
     *
     * @param limit 每轮最多条数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select s.*, t.status = 'ACTIVE' as tenant_active,
                   coalesce(st.code, p.code) as scope_code, coalesce(st.name, p.name) as scope_name
              from report_schedule s
              join tenant t on t.id = s.tenant_id
              left join project p on p.tenant_id = s.tenant_id and p.id = s.scope_project_id
              left join site st on st.tenant_id = s.tenant_id and st.id = s.scope_site_id
             where s.enabled and s.next_run_at <= now()
             order by s.next_run_at, s.id
             limit #{limit}
               for update of s skip locked
            """)
    @Results(id = "dueSchedule", value = {
            @Result(column = "params", property = "params", typeHandler = JsonNodeTypeHandler.class),
            @Result(column = "extra_emails", property = "extraEmails", typeHandler = StringListArrayTypeHandler.class)
    })
    List<DueSchedule> lockDue(@Param("limit") int limit);

    /**
     * 插入一条定时运行，与租户上下文的 {@link ReportRunMapper#insertScheduledRun} 同一条 SQL。
     *
     * @return 1 = 已插入；0 = 该周期已有定时运行
     */
    @InterceptorIgnore(tenantLine = "true")
    @Insert(ReportRunMapper.INSERT_SCHEDULED_RUN)
    int insertScheduledRun(ReportRun run);

    /**
     * 自动停用计划（入队时规则无法解析，{@code disabled_reason = INVALID_RULE}）：{@code enabled = false}、
     * {@code next_run_at = null}（显式 SET，满足 {@code ck_report_schedule_enabled}）、写原因、{@code version + 1}。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update report_schedule
               set enabled = false, next_run_at = null, disabled_reason = #{reason}, version = version + 1,
                   updated_at = now()
             where id = #{id}
            """)
    void autoDisable(@Param("id") long id, @Param("reason") String reason);

    /** 把计划的下次运行时刻推到 nextRunAt（只改这一列）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("update report_schedule set next_run_at = #{nextRunAt} where id = #{id}")
    void advance(@Param("id") long id, @Param("nextRunAt") Instant nextRunAt);

    /**
     * 删除创建早于 cutoff 的运行记录（含内容），按创建时刻升序最多 limit 条；{@code skip locked} 让清扫不等待正在处理的行。
     *
     * @return 删除的行数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("""
            delete from report_run
             where id in (select id from report_run
                           where created_at < #{cutoff}
                           order by created_at
                           limit #{limit}
                           for update skip locked)
            """)
    int deleteRunsBefore(@Param("cutoff") Instant cutoff, @Param("limit") int limit);

    /**
     * 一条被认领的运行。
     *
     * @param id         运行 id
     * @param tenantId   所属租户（之后在该租户上下文中处理）
     * @param scheduleId 所属计划
     * @param token      租约令牌：认领时写入的 {@code next_attempt_at}（= now + 租约），结果写回都比对它
     * @param due        认领前的到期时刻（处理顺序用：RETURNING 的行序不保证）
     */
    record Claim(long id, long tenantId, long scheduleId, Instant token, Instant due) {
    }

    /**
     * 崩溃循环兜底（最终审查修复）：租约已过期、仍为 GENERATING 的运行说明上一次生成中途进程退出（如 OOM）。重新认领前，
     * 「再计一次就到上限」的（{@code attempts + 1 >= maxAttempts}）直接记 FAILED(GENERATION_ERROR)、计入这一次，不再认领——
     * 否则一条会拉崩进程的运行每个租约周期都被重新认领一次。须在 {@link #claimGeneration} 之前调用，语句自动提交。
     *
     * @param now         应用时钟的当前时刻
     * @param maxAttempts 失败次数上限（{@code ReportFailures.MAX_ATTEMPTS}）
     * @return 记为失败的条数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update report_run
               set state = 'FAILED', reason = 'GENERATION_ERROR', attempts = attempts + 1,
                   last_error = '生成未完成即中断（进程退出或租约过期），次数已达上限'
             where state = 'GENERATING' and next_attempt_at <= #{now} and attempts + 1 >= #{maxAttempts}
            """)
    int failCrashedGenerations(@Param("now") Instant now, @Param("maxAttempts") int maxAttempts);

    /**
     * 生成认领（spec 5.3）：以 {@code for update skip locked} 取到期的 PENDING 与租约已过期的 GENERATING 运行（最多 n 条，
     * 按下次尝试时刻、id），同一条语句里置 {@code state = GENERATING}、{@code next_attempt_at = leaseUntil}（租约令牌）后返回。
     * 语句自动提交（不在事务内调用）；生成在之后进行，进程中途退出时租约到期由任一实例重新认领。
     * 重新认领租约过期的 GENERATING 行时 {@code attempts + 1}（上一次生成没有写回任何结果，算一次失败；最终审查修复），
     * 到上限的已由 {@link #failCrashedGenerations} 先行结束。本批超过半个租约而释放的行退回 PENDING，不计次数。
     *
     * @param now        应用时钟的当前时刻
     * @param leaseUntil now + 租约（10 分钟）
     * @param n          每轮最多条数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            with c as (
              select id, next_attempt_at as due from report_run
               where state in ('PENDING', 'GENERATING') and next_attempt_at <= #{now}
               order by next_attempt_at, id
               limit #{n}
               for update skip locked
            )
            update report_run r set state = 'GENERATING', next_attempt_at = #{leaseUntil},
                   attempts = case when r.state = 'GENERATING' then r.attempts + 1 else r.attempts end,
                   last_error = case when r.state = 'GENERATING' then '上次生成未完成即中断（进程退出或租约过期）'
                                     else r.last_error end
              from c where r.id = c.id
            returning r.id, r.tenant_id, r.schedule_id, r.next_attempt_at, c.due
            """)
    @ConstructorArgs({
            @Arg(column = "id", javaType = long.class),
            @Arg(column = "tenant_id", javaType = long.class),
            @Arg(column = "schedule_id", javaType = long.class),
            @Arg(column = "next_attempt_at", javaType = Instant.class),
            @Arg(column = "due", javaType = Instant.class)
    })
    List<Claim> claimGeneration(@Param("now") Instant now, @Param("leaseUntil") Instant leaseUntil, @Param("n") int n);

    /**
     * 发送认领（spec 5.3、5.4，只在有邮件通道时调用）：以 {@code for update skip locked} 取到期的 READY 运行（最多 n 条，
     * 按下次尝试时刻、id），状态保持 READY，只把 {@code next_attempt_at} 推到 leaseUntil 作租约令牌。语句自动提交；
     * 发送在之后、事务之外进行，进程在发送后、记结果前退出时租约到期重发（邮件至少一次）。
     *
     * @param now        应用时钟的当前时刻
     * @param leaseUntil now + 发送租约（5 分钟）
     * @param n          每轮最多条数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            with c as (
              select id, next_attempt_at as due from report_run
               where state = 'READY' and next_attempt_at <= #{now}
               order by next_attempt_at, id
               limit #{n}
               for update skip locked
            )
            update report_run r set next_attempt_at = #{leaseUntil}
              from c where r.id = c.id
            returning r.id, r.tenant_id, r.schedule_id, r.next_attempt_at, c.due
            """)
    @ConstructorArgs({
            @Arg(column = "id", javaType = long.class),
            @Arg(column = "tenant_id", javaType = long.class),
            @Arg(column = "schedule_id", javaType = long.class),
            @Arg(column = "next_attempt_at", javaType = Instant.class),
            @Arg(column = "due", javaType = Instant.class)
    })
    List<Claim> claimSend(@Param("now") Instant now, @Param("leaseUntil") Instant leaseUntil, @Param("n") int n);
}
