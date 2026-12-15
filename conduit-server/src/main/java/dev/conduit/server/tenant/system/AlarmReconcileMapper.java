package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;

/**
 * 系统模式下跨租户的告警对账与保留期清理（{@code AlarmReconciler} 专用，须经
 * {@code TenantContext.callAsSystemQuietly("alarm-reconcile", …)} 调用）。
 *
 * <p>对账：每个方法是一条 CTE 语句，把满足条件的 ACTIVE 告警一次记为已恢复（恢复时刻为发现时刻、写原因；已确认的同时写
 * 关闭时刻，取确认与恢复中较晚的），并按返回的行写 RECOVERED 事件（已关闭的再写 CLOSED 事件，与 AlarmWriter 的恢复规则一致）。
 * <b>不写通知</b>（管理性结束，spec 不要求通知）。条件 UPDATE 只改仍为 ACTIVE 的行，多实例并行与规则运行时的恢复并发时
 * 行锁串行、各只改一次。返回值为本次恢复的告警条数。
 */
@Mapper
public interface AlarmReconcileMapper {

    /** 恢复语句的公共前半：把满足下面条件的活跃告警记为已恢复。 */
    String RECOVER_HEAD = """
            with rec as (
              update alarm a
                 set status = 'RECOVERED', recovered_at = #{now}::timestamptz, recover_reason = #{reason},
                     closed_at = case when a.acked_at is null then null
                                      else greatest(a.acked_at, #{now}::timestamptz) end
               where a.status = 'ACTIVE' and (
            """;

    /** 恢复语句的公共后半：写 RECOVERED / CLOSED 事件（同一告警先 RECOVERED 后 CLOSED，按 id 顺序插入），返回恢复条数。 */
    String RECOVER_TAIL = """
              ) returning a.id, a.tenant_id, a.closed_at
            ), timeline as (
              insert into alarm_event (tenant_id, alarm_id, kind, at, message)
              select tenant_id, id, kind, at, message
                from (select tenant_id, id, 'RECOVERED' as kind, #{now}::timestamptz as at, #{reason} as message, 0 as ord
                        from rec
                      union all
                      select tenant_id, id, 'CLOSED', closed_at, null, 1 from rec where closed_at is not null) e
               order by id, ord
            )
            select count(*) from rec
            """;

    /** 规则已删除：规则引用已置空（外键 on delete set null）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select(RECOVER_HEAD + "a.rule_id is null" + RECOVER_TAIL)
    int recoverRuleDeleted(@Param("now") OffsetDateTime now, @Param("reason") String reason);

    /** 规则已停用。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select(RECOVER_HEAD + """
            exists (select 1 from alarm_rule r where r.tenant_id = a.tenant_id and r.id = a.rule_id and not r.enabled)
            """ + RECOVER_TAIL)
    int recoverRuleDisabled(@Param("now") OffsetDateTime now, @Param("reason") String reason);

    /** 设备已停用。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select(RECOVER_HEAD + """
            exists (select 1 from device d where d.tenant_id = a.tenant_id and d.id = a.device_id and d.status = 'DISABLED')
            """ + RECOVER_TAIL)
    int recoverDeviceDisabled(@Param("now") OffsetDateTime now, @Param("reason") String reason);

    /** 设备已退役。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select(RECOVER_HEAD + """
            exists (select 1 from device d where d.tenant_id = a.tenant_id and d.id = a.device_id and d.status = 'RETIRED')
            """ + RECOVER_TAIL)
    int recoverDeviceRetired(@Param("now") OffsetDateTime now, @Param("reason") String reason);

    /**
     * 设备已不在规则范围：设备产品与规则产品不同，或规则限定了站点而设备在别的站点，或规则限定了项目而设备所在站点属于别的项目。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select(RECOVER_HEAD + """
            exists (select 1
                      from alarm_rule r
                      join device d on d.tenant_id = r.tenant_id and d.id = a.device_id
                      join site s on s.tenant_id = d.tenant_id and s.id = d.site_id
                     where r.tenant_id = a.tenant_id and r.id = a.rule_id
                       and (d.product_id <> r.product_id
                            or (r.scope_site_id is not null and d.site_id <> r.scope_site_id)
                            or (r.scope_project_id is not null and s.project_id <> r.scope_project_id)))
            """ + RECOVER_TAIL)
    int recoverOutOfScope(@Param("now") OffsetDateTime now, @Param("reason") String reason);

    /**
     * 删除关闭时刻早于 cutoff 的告警（时间线与通知记录随之级联删除）；活跃与待确认的告警没有关闭时刻，不会被删。
     * 每次最多 limit 条，调用方循环到不足 limit 为止。
     *
     * @return 删除条数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("""
            delete from alarm
             where id in (select id from alarm
                           where closed_at is not null and closed_at < #{cutoff}
                           order by closed_at
                           limit #{limit})
            """)
    int purgeClosedBefore(@Param("cutoff") OffsetDateTime cutoff, @Param("limit") int limit);

    /** 删除创建早于 cutoff 的副作用键行（每次最多 limit 条）。重放的可回溯范围远小于保留期，过期键行不再有用。 */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("""
            delete from alarm_effect_key
             where effect_key in (select effect_key from alarm_effect_key where created_at < #{cutoff} limit #{limit})
            """)
    int purgeKeysBefore(@Param("cutoff") OffsetDateTime cutoff, @Param("limit") int limit);
}
