package dev.conduit.server.report;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import dev.conduit.server.tenant.TenantContext;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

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
}
