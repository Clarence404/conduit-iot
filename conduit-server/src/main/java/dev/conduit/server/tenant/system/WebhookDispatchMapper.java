package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import dev.conduit.server.webhook.Webhook;
import dev.conduit.server.webhook.WebhookDelivery;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 系统模式下跨租户的推送认领、结果写回与清理（{@code WebhookDispatcher} 专用，须经
 * {@code TenantContext.callAsSystemQuietly("webhook-dispatch", …)} 调用，V0.7-B）。时刻一律由调用方传入（应用时钟）。
 * 认领把 {@code next_attempt_at} 推后作租约，结果写回比对它：失去租约的旧持有者写不进去。
 */
@Mapper
public interface WebhookDispatchMapper {

    /** 有活可干的推送。 */
    record Target(long id, long tenantId, boolean probing) {
    }

    /** 生成告警报文所需的数据。 */
    record AlarmSource(String tenantCode, String deviceKey, String deviceName, String productKey, String siteCode,
                       String projectCode, long alarmId, Long ruleId, String ruleName, String ruleType, String severity,
                       String alarmStatus, OffsetDateTime openedAt, OffsetDateTime recoveredAt, OffsetDateTime closedAt,
                       String value, String message, String actorName, String note, String locale) {
    }

    /** 生成设备上下线报文所需的数据。 */
    record DeviceSource(String tenantCode, String deviceKey, String deviceName, String productKey, String siteCode,
                        String projectCode, String locale) {
    }

    /** 各租户中勾选了上下线的（启用的推送），用于规则运行时判断要不要处理。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select distinct tenant_id from webhook where enabled and on_presence")
    List<Long> presenceTenants();

    /**
     * 有到期记录的启用推送（租户启用）；异常的只在到了试探时刻才算，且不看单条的下次时刻。随机次序，避免总是同几个先占名额。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select w.id, w.tenant_id, w.probe_at is not null as probing
              from webhook w join tenant t on t.id = w.tenant_id and t.status = 'ACTIVE'
             where w.enabled and case when w.probe_at is null
                    then exists (select 1 from webhook_delivery d where d.webhook_id = w.id and d.status = 'PENDING'
                                    and d.next_attempt_at <= #{now} and d.expires_at > #{now})
                    else w.probe_at <= #{now} and exists (select 1 from webhook_delivery d where d.webhook_id = w.id
                                    and d.status = 'PENDING' and d.expires_at > #{now}) end
             order by random() limit 500
            """)
    @Options(useCache = false)
    List<Target> dueTargets(@Param("now") OffsetDateTime now);

    /** 占住一次试探机会：把试探时刻推后，多个实例只有一个成功。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("update webhook set probe_at = #{next} where id = #{id} and enabled and probe_at <= #{now}")
    int takeProbe(@Param("id") long id, @Param("now") OffsetDateTime now, @Param("next") OffsetDateTime next);

    /** 认领：到期、且同一顺序键前面没有未完成的记录；多实例靠 skip locked 与锁后复核各拿各的。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            update webhook_delivery x set next_attempt_at = #{lease}, last_attempt_at = #{now}
             where x.id in (
                   select d.id from webhook_delivery d
                    where d.webhook_id = #{id} and d.status = 'PENDING' and d.next_attempt_at <= #{now} and d.expires_at > #{now}
                      and not exists (select 1 from webhook_delivery p where p.webhook_id = d.webhook_id
                                         and p.order_key = d.order_key and p.status = 'PENDING' and p.id < d.id)
                    order by d.id limit #{limit} for update of d skip locked)
            returning x.*
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<WebhookDelivery> claim(@Param("id") long id, @Param("now") OffsetDateTime now,
                                @Param("lease") OffsetDateTime lease, @Param("limit") int limit);

    /**
     * 试探时认领一条：不看下次时刻，取最久没试过的（不是最早的），一条对方总拒绝的记录不会把后面的一直挡住。
     * 正在发送中的（租约内）不取。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            update webhook_delivery x set next_attempt_at = #{lease}, last_attempt_at = #{now}
             where x.id in (
                   select d.id from webhook_delivery d
                    where d.webhook_id = #{id} and d.status = 'PENDING' and d.expires_at > #{now}
                      and (d.last_attempt_at is null or d.last_attempt_at <= #{idleBefore})
                      and not exists (select 1 from webhook_delivery p where p.webhook_id = d.webhook_id
                                         and p.order_key = d.order_key and p.status = 'PENDING' and p.id < d.id)
                    order by d.last_attempt_at nulls first, d.id limit 1 for update of d skip locked)
            returning x.*
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<WebhookDelivery> claimProbe(@Param("id") long id, @Param("now") OffsetDateTime now,
                                     @Param("lease") OffsetDateTime lease, @Param("idleBefore") OffsetDateTime idleBefore);

    /** 推送当前的配置（地址、密钥密文等）；已删除或已停用返回 null。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select id, tenant_id, url, secret_enc, prev_secret_enc, prev_secret_until, authorization_enc, enabled,
                   consecutive_failures, probe_at, last_success_at, version
              from webhook where id = #{id} and enabled
            """)
    @Options(useCache = false)
    Webhook config(@Param("id") long id);

    /** 告警报文的来源；时间线行已随设备删除时返回 null。语言取推送创建人的（只认本租户用户与平台管理员）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select t.code as tenant_code, d.device_key, d.name as device_name, p.product_key, s.code as site_code,
                   pr.code as project_code, a.id as alarm_id, a.rule_id, a.rule_name, a.rule_type, a.severity,
                   a.status as alarm_status, a.opened_at, a.recovered_at, a.closed_at, e.value, e.message, e.actor_name,
                   e.note, u.locale
              from webhook_delivery x
              join webhook w on w.id = x.webhook_id
              join alarm_event e on e.id = x.alarm_event_id
              join alarm a on a.tenant_id = e.tenant_id and a.id = e.alarm_id
              join device d on d.tenant_id = a.tenant_id and d.id = a.device_id
              join product p on p.tenant_id = d.tenant_id and p.id = d.product_id
              join site s on s.tenant_id = d.tenant_id and s.id = d.site_id
              join project pr on pr.tenant_id = s.tenant_id and pr.id = s.project_id
              join tenant t on t.id = x.tenant_id
              left join app_user u on u.username = w.created_by_name and (u.tenant_id = w.tenant_id or u.tenant_id is null)
             where x.id = #{deliveryId}
            """)
    AlarmSource alarmSource(@Param("deliveryId") long deliveryId);

    /** 设备上下线报文的来源；设备已删除时返回 null。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select t.code as tenant_code, d.device_key, d.name as device_name, p.product_key, s.code as site_code,
                   pr.code as project_code, u.locale
              from webhook_delivery x
              join webhook w on w.id = x.webhook_id
              join device d on d.tenant_id = x.tenant_id and d.id = x.device_id
              join product p on p.tenant_id = d.tenant_id and p.id = d.product_id
              join site s on s.tenant_id = d.tenant_id and s.id = d.site_id
              join project pr on pr.tenant_id = s.tenant_id and pr.id = s.project_id
              join tenant t on t.id = x.tenant_id
              left join app_user u on u.username = w.created_by_name and (u.tenant_id = w.tenant_id or u.tenant_id is null)
             where x.id = #{deliveryId}
            """)
    DeviceSource deviceSource(@Param("deliveryId") long deliveryId);

    /** 保存首次生成的报文（之后不变）；已失去租约时 0。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update webhook_delivery set body = #{body}
             where id = #{id} and status = 'PENDING' and next_attempt_at = #{token} and body is null
            """)
    int saveBody(@Param("id") long id, @Param("token") OffsetDateTime token, @Param("body") String body);

    /** 结束一条（成功或放弃）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update webhook_delivery
               set status = #{status}, attempts = attempts + #{attempt}, error = #{error}, http_status = #{httpStatus},
                   duration_ms = #{durationMs}, finished_at = #{now}
             where id = #{id} and status = 'PENDING' and next_attempt_at = #{token}
            """)
    int finish(@Param("id") long id, @Param("token") OffsetDateTime token, @Param("status") String status,
               @Param("attempt") int attempt, @Param("error") String error, @Param("httpStatus") Integer httpStatus,
               @Param("durationMs") Integer durationMs, @Param("now") OffsetDateTime now);

    /**
     * 记一次失败：次数加一、推后到 {@code next}。已失败满 {@code maxAttempts} 次而推送的连续失败还不到 {@code breakAfter}
     * （期间有别的发成功过），说明对方只拒绝这一条，记 FAILED；地址整体不可用时不按次数放弃，等恢复或到期。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update webhook_delivery d
               set attempts = d.attempts + 1, error = #{error}, http_status = #{httpStatus}, duration_ms = #{durationMs},
                   next_attempt_at = #{next},
                   status = case when d.attempts + 1 >= #{maxAttempts} and w.probe_at is null
                                      and w.consecutive_failures + 1 < #{breakAfter}
                                 then 'FAILED' else 'PENDING' end,
                   finished_at = case when d.attempts + 1 >= #{maxAttempts} and w.probe_at is null
                                           and w.consecutive_failures + 1 < #{breakAfter}
                                      then #{now}::timestamptz end
              from webhook w
             where d.id = #{id} and d.status = 'PENDING' and d.next_attempt_at = #{token} and w.id = d.webhook_id
            """)
    int fail(@Param("id") long id, @Param("token") OffsetDateTime token, @Param("error") String error,
             @Param("httpStatus") Integer httpStatus, @Param("durationMs") Integer durationMs,
             @Param("next") OffsetDateTime next, @Param("maxAttempts") int maxAttempts, @Param("breakAfter") int breakAfter,
             @Param("now") OffsetDateTime now);

    /** 没有发出就退回（密钥解不开等），不计次数。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update webhook_delivery set next_attempt_at = #{next}
             where id = #{id} and status = 'PENDING' and next_attempt_at = #{token}
            """)
    int release(@Param("id") long id, @Param("token") OffsetDateTime token, @Param("next") OffsetDateTime next);

    /** 推送成功一次：清连续失败，结束异常。返回更新前是否异常（以库为准：可能是同批的另一条刚置的）；已删除返回 null。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            update webhook w set consecutive_failures = 0, probe_at = null, last_success_at = #{now}, last_result_at = #{now},
                   last_error = null, last_http_status = #{httpStatus}
              from (select id, probe_at from webhook where id = #{id} for no key update) o
             where w.id = o.id returning o.probe_at is not null
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    Boolean healthy(@Param("id") long id, @Param("now") OffsetDateTime now, @Param("httpStatus") Integer httpStatus);

    /** 恢复后把积压的全部改为立即到期，已试次数最多记 {@code attempts}（租约内的除外）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update webhook_delivery set next_attempt_at = #{now}, attempts = least(attempts, #{attempts})
             where webhook_id = #{id} and status = 'PENDING'
               and (last_attempt_at is null or last_attempt_at <= #{idleBefore})
            """)
    int wake(@Param("id") long id, @Param("now") OffsetDateTime now, @Param("idleBefore") OffsetDateTime idleBefore,
             @Param("attempts") int attempts);

    /**
     * 推送失败一次：连续失败加一，返回新的次数。不是试探（{@code probing} 为 false）时最多加到 {@code breakAfter}：
     * 同一批并发失败一起越过门槛，不应让首次试探就等上几分钟。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            update webhook set consecutive_failures = case when #{probing} then consecutive_failures + 1
                                    else least(consecutive_failures + 1, greatest(consecutive_failures, #{breakAfter})) end,
                   last_result_at = #{now}, last_error = #{error},
                   last_http_status = #{httpStatus} where id = #{id} returning consecutive_failures
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    Integer unhealthy(@Param("id") long id, @Param("now") OffsetDateTime now, @Param("error") String error,
                      @Param("httpStatus") Integer httpStatus, @Param("probing") boolean probing,
                      @Param("breakAfter") int breakAfter);

    /** 转为（或继续）异常，下次试探在 {@code probeAt}；期间已有成功的不改。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update webhook set probe_at = #{probeAt}, last_error = #{error}
             where id = #{id} and consecutive_failures >= #{failures}
            """)
    int probeLater(@Param("id") long id, @Param("probeAt") OffsetDateTime probeAt, @Param("error") String error,
                   @Param("failures") int failures);

    /** 到期（事件发生 72 小时后）仍没发出的记失败。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update webhook_delivery set status = 'FAILED', error = 'EXPIRED', finished_at = #{now}
             where status = 'PENDING' and expires_at <= #{now} and next_attempt_at <= #{leaseFree}
            """)
    int expire(@Param("now") OffsetDateTime now, @Param("leaseFree") OffsetDateTime leaseFree);

    /** 已停用推送上残留的待发记录（停用与写告警并发时可能漏下）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update webhook_delivery d set status = 'ABANDONED', error = 'DISABLED', finished_at = #{now}
              from webhook w where w.id = d.webhook_id and not w.enabled and d.status = 'PENDING'
            """)
    int abandonDisabled(@Param("now") OffsetDateTime now);

    /** 每个推送只留最新的 {@code cap} 条待发，更早的记失败；正在发送的（租约内）留给发送结果。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update webhook_delivery set status = 'FAILED', error = 'BACKLOG', finished_at = #{now}
             where status = 'PENDING' and (last_attempt_at is null or last_attempt_at <= #{idleBefore}) and id in (
                   select id from (select id, row_number() over (partition by webhook_id order by id desc) as rn
                                     from webhook_delivery where status = 'PENDING') r where r.rn > #{cap})
            """)
    int trimBacklog(@Param("cap") int cap, @Param("now") OffsetDateTime now, @Param("idleBefore") OffsetDateTime idleBefore);

    /** 删除创建早于 cutoff 的已结束记录，每次最多 limit 条。 */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("""
            delete from webhook_delivery where id in (
                   select id from webhook_delivery where created_at < #{cutoff} and status <> 'PENDING' limit #{limit})
            """)
    int purge(@Param("cutoff") OffsetDateTime cutoff, @Param("limit") int limit);

    /** 待发总数（指标）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select count(*) from webhook_delivery where status = 'PENDING'")
    @Options(useCache = false)
    long pendingCount();

    /** 异常的推送数（指标）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select count(*) from webhook where enabled and probe_at is not null")
    @Options(useCache = false)
    long abnormalCount();
}
