package dev.conduit.server.report;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import dev.conduit.server.tenant.TenantContext;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

/** 报表运行记录的 MyBatis-Plus Mapper，受租户拦截器过滤（只见当前租户的运行）。 */
@Mapper
public interface ReportRunMapper extends BaseMapper<ReportRun> {

    /**
     * 定时运行的入队语句（V0.6-C spec 5.2），租户上下文（{@link #insertScheduledRun}）与系统模式
     * （{@code ReportScheduleSystemMapper#insertScheduledRun}）共用同一条 SQL。参数为 {@link ReportRun}，
     * 取 tenantId、scheduleId、periodStart、periodEnd、periodLabel、definition；其余列取缺省值（PENDING、立即到期）。
     * 冲突（唯一索引 {@code uk_report_run_scheduled}：同一计划同一周期（起点与终点）已有定时运行）时不插入。
     */
    String INSERT_SCHEDULED_RUN = """
            insert into report_run (tenant_id, schedule_id, trigger, period_start, period_end, period_label, definition)
            values (#{tenantId}, #{scheduleId}, 'SCHEDULED', #{periodStart}, #{periodEnd}, #{periodLabel},
                    #{definition,typeHandler=dev.conduit.server.command.JsonNodeTypeHandler})
            on conflict do nothing
            """;

    /**
     * 在当前租户上下文中插入一条定时运行（修改 / 启用计划时补入已到期的运行，spec 4.2）。
     * <p>tenant_id 显式写入，租户拦截器不改写这条 insert，因此 {@code run.tenantId} 必须取自调用方已锁住的计划行
     * （{@code select … for update} 读出的 tenant_id），不得取自请求参数；外键 {@code (tenant_id, schedule_id)} 只保证它与计划一致。
     * 线程已绑定租户时另校验两者相等，不等即抛 {@link IllegalStateException}（不插入）。
     *
     * @param run 待插入的运行（tenantId 为锁住的计划行的租户）
     * @return 1 = 已插入；0 = 该周期已有定时运行
     * @throws IllegalArgumentException run 缺少 tenantId
     * @throws IllegalStateException    tenantId 与当前绑定的租户不同
     */
    default int insertScheduledRun(ReportRun run) {
        if (run.getTenantId() == null) {
            throw new IllegalArgumentException("定时运行缺少 tenantId");
        }
        Long current = TenantContext.get();
        if (current != null && !current.equals(run.getTenantId())) {
            throw new IllegalStateException("定时运行的租户与当前租户不同: " + run.getTenantId() + " != " + current);
        }
        return insertScheduledRunRow(run);
    }

    /** {@link #insertScheduledRun} 的语句本体；调用方一律经 {@link #insertScheduledRun}，不直接调用。 */
    @Insert(INSERT_SCHEDULED_RUN)
    int insertScheduledRunRow(ReportRun run);

    /**
     * 读运行的文件内容（gzip 的 CSV），是读取 {@code content} 列的唯一入口。
     *
     * @return 内容字节；运行不存在（含属于其他租户）或没有内容时为 null
     */
    default byte[] selectContent(long runId) {
        List<byte[]> rows = selectContentRows(runId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** {@link #selectContent} 的查询本体：MyBatis 会把 {@code byte[]} 返回类型当作 Byte 数组结果集，须以列表承接。 */
    @Select("select content from report_run where id = #{runId}")
    List<byte[]> selectContentRows(@Param("runId") long runId);

    /**
     * 一组计划各自最近的一次运行（按创建时刻，同时刻取 id 较大者），一次查询（{@code distinct on}），不读内容与定义。
     *
     * @param scheduleIds 非空
     */
    @Select("""
            <script>
            select distinct on (schedule_id) id, schedule_id, state, reason, period_label, created_at
              from report_run
             where schedule_id in
            <foreach collection="scheduleIds" item="id" open="(" separator="," close=")">#{id}</foreach>
             order by schedule_id, created_at desc, id desc
            </script>
            """)
    List<ReportRun> selectLatestBySchedules(@Param("scheduleIds") Collection<Long> scheduleIds);

    // ------------------------------------------------------------------ 结果写回（V0.6-C spec 5.3、5.4）
    // 全部带租约令牌条件 next_attempt_at = #{token}（认领时写入的租约截止时刻）与源状态条件（生成为 GENERATING，发送为 READY）：
    // 返回 0 = 已失去租约（被他人重新认领、已删除）或已离开该状态，调用方丢弃结果并记 WARN。终态的 next_attempt_at 仍等于令牌，
    // 源状态条件保证提交确认丢失后的重试（同一令牌）不会把终态改回去。时刻一律按应用时钟（同认领）。

    /**
     * 生成成功：写内容、行数、未压缩字节数、摘要，{@code state = READY}、{@code attempts = 0}（发送重新计次）、
     * {@code next_attempt_at = now}（下一次发送认领即取到），清除原因与上次错误。只改 GENERATING 的行。
     *
     * @return 1 = 已写回；0 = 已失去租约
     */
    @Update("""
            update report_run
               set state = 'READY', reason = null, content = #{content}, row_count = #{rowCount},
                   size_bytes = #{sizeBytes}, summary = #{summary}, locale = #{locale}, generated_at = #{now}, attempts = 0,
                   last_error = null, next_attempt_at = #{now}
             where id = #{id} and next_attempt_at = #{token} and state = 'GENERATING'
            """)
    int completeGeneration(@Param("id") long id, @Param("token") Instant token, @Param("content") byte[] content,
                           @Param("rowCount") long rowCount, @Param("sizeBytes") long sizeBytes,
                           @Param("summary") String summary, @Param("locale") String locale, @Param("now") Instant now);

    /**
     * 超限（spec 5.5）：不存内容，{@code state = READY}、{@code reason = TOO_LARGE}，摘要写明超限说明；发送阶段发一封没有附件的
     * 通知后记 FAILED。{@code attempts = 0}，{@code next_attempt_at = now}。只改 GENERATING 的行。
     */
    @Update("""
            update report_run
               set state = 'READY', reason = 'TOO_LARGE', content = null, row_count = null, size_bytes = null,
                   summary = #{summary}, locale = #{locale}, generated_at = #{now}, attempts = 0, last_error = null,
                   next_attempt_at = #{now}
             where id = #{id} and next_attempt_at = #{token} and state = 'GENERATING'
            """)
    int markTooLarge(@Param("id") long id, @Param("token") Instant token, @Param("summary") String summary,
                     @Param("locale") String locale, @Param("now") Instant now);

    /**
     * 可重试失败：写失败次数、下次尝试时刻与上次错误，状态由 {@code from} 改为 {@code back}（生成 GENERATING → PENDING，
     * 发送 READY → READY）。原因列不变（超限通知行仍是 TOO_LARGE）。
     */
    @Update("""
            update report_run
               set state = #{back}, attempts = #{attempts}, next_attempt_at = #{nextAttemptAt},
                   last_error = #{lastError,jdbcType=VARCHAR}
             where id = #{id} and next_attempt_at = #{token} and state = #{from}
            """)
    int retry(@Param("id") long id, @Param("token") Instant token, @Param("from") RunState from,
              @Param("attempts") int attempts, @Param("nextAttemptAt") Instant nextAttemptAt,
              @Param("lastError") String lastError, @Param("back") RunState back);

    /**
     * 由 {@code from} 结束为终态（FAILED / SKIPPED），写原因与上次错误（可为 null）；{@code attempts} 非空时一并写失败次数
     * （重试耗尽的第 5 次失败）。
     */
    @Update("""
            update report_run
               set state = #{state}, reason = #{reason,jdbcType=VARCHAR}, last_error = #{lastError,jdbcType=VARCHAR},
                   attempts = coalesce(#{attempts,jdbcType=INTEGER}, attempts)
             where id = #{id} and next_attempt_at = #{token} and state = #{from}
            """)
    int finish(@Param("id") long id, @Param("token") Instant token, @Param("from") RunState from,
               @Param("state") RunState state, @Param("reason") RunReason reason, @Param("lastError") String lastError,
               @Param("attempts") Integer attempts);

    /**
     * 发送结束（spec 5.4、5.5，只改 READY 的行）：写终态、原因、收件人个数与发出时刻，清除上次错误。
     * 正常为 SENT（原因为空或 NO_RECIPIENTS）；超限通知为 FAILED + TOO_LARGE。
     *
     * @param sentAt 发出时刻；没有发出任何邮件时为 null
     */
    @Update("""
            update report_run
               set state = #{state}, reason = #{reason,jdbcType=VARCHAR}, recipient_count = #{recipientCount},
                   sent_at = #{sentAt,jdbcType=TIMESTAMP_WITH_TIMEZONE}, last_error = null
             where id = #{id} and next_attempt_at = #{token} and state = 'READY'
            """)
    int completeSend(@Param("id") long id, @Param("token") Instant token, @Param("state") RunState state,
                     @Param("reason") RunReason reason, @Param("recipientCount") int recipientCount,
                     @Param("sentAt") Instant sentAt);

    /**
     * 释放租约（本批用时超过租约一半时，其余未处理的行）：把 {@code next_attempt_at} 改为 now，立即可被重新认领；生成中的行退回
     * PENDING（重新认领 GENERATING 会被当作崩溃计一次失败），发送的行保持 READY。
     */
    @Update("""
            update report_run set next_attempt_at = #{now},
                   state = case when state = 'GENERATING' then 'PENDING' else state end
             where id = #{id} and next_attempt_at = #{token} and state = #{from}
            """)
    int release(@Param("id") long id, @Param("token") Instant token, @Param("from") RunState from,
                @Param("now") Instant now);
}
