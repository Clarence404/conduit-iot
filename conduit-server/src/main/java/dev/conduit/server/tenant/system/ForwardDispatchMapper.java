package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import dev.conduit.server.alarm.StringListArrayTypeHandler;
import dev.conduit.server.forward.DataForward;
import dev.conduit.server.forward.ForwardBatch;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 系统模式下跨租户的数据转发配置读取、批次认领、结果写回与清理（须经
 * {@code TenantContext.callAsSystemQuietly("forward-dispatch", …)} 调用，V0.7-B 第二批）。时刻一律由调用方传入（应用时钟）。
 * 认领把 {@code next_attempt_at} 推后作租约，结果写回比对它：失去租约的旧持有者写不进去。与事件推送不同，批次之间不保证先后。
 */
@Mapper
public interface ForwardDispatchMapper {

    /** 有活可干的转发。 */
    record Target(long id, long tenantId, boolean probing) {
    }

    /** 占用空间超过上限的转发。 */
    record Usage(long id, long pending, long total) {
    }

    /** 每批除正文外的行与索引开销（字节，估计值）：批次小而多时它比正文还大，不计入会使空间上限失真。 */
    int ROW_OVERHEAD = 600;

    /** 全部启用的转发及其筛选条件（租户启用），供规则运行时取数。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select f.id, f.tenant_id, p.product_key, f.properties, f.scope_project_id, f.scope_site_id
              from data_forward f join tenant t on t.id = f.tenant_id and t.status = 'ACTIVE'
              left join product p on p.tenant_id = f.tenant_id and p.id = f.product_id
             where f.enabled
            """)
    @Results(@Result(property = "properties", column = "properties", typeHandler = StringListArrayTypeHandler.class))
    @Options(useCache = false)
    List<FilterRow> filters();

    /** {@link #filters()} 的一行；{@code productKey} 空 = 全部产品，{@code properties} 空 = 全部测点。 */
    @lombok.Data
    class FilterRow {
        private long id;
        private long tenantId;
        private String productKey;
        private List<String> properties;
        private Long scopeProjectId;
        private Long scopeSiteId;
    }

    /** 有到期批次的启用转发（租户启用）；异常的只在到了试探时刻才算。随机次序，避免总是同几个先占名额。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select f.id, f.tenant_id, f.probe_at is not null as probing
              from data_forward f join tenant t on t.id = f.tenant_id and t.status = 'ACTIVE'
             where f.enabled and case when f.probe_at is null
                    then exists (select 1 from data_forward_batch b where b.forward_id = f.id and b.status = 'PENDING'
                                    and b.next_attempt_at <= #{now} and b.expires_at > #{now})
                    else f.probe_at <= #{now} and exists (select 1 from data_forward_batch b where b.forward_id = f.id
                                    and b.status = 'PENDING' and b.expires_at > #{now}) end
             order by random() limit 500
            """)
    @Options(useCache = false)
    List<Target> dueTargets(@Param("now") OffsetDateTime now);

    /** 占住一次试探机会：把试探时刻推后，多个实例只有一个成功。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("update data_forward set probe_at = #{next} where id = #{id} and enabled and probe_at <= #{now}")
    int takeProbe(@Param("id") long id, @Param("now") OffsetDateTime now, @Param("next") OffsetDateTime next);

    /** 认领到期的批次，旧的在前；多实例靠 skip locked 各拿各的。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            update data_forward_batch x set next_attempt_at = #{lease}, last_attempt_at = #{now}
             where x.id in (
                   select id from data_forward_batch
                    where forward_id = #{id} and status = 'PENDING' and next_attempt_at <= #{now} and expires_at > #{now}
                    order by id limit #{limit} for update skip locked)
            returning x.*
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<ForwardBatch> claim(@Param("id") long id, @Param("now") OffsetDateTime now,
                             @Param("lease") OffsetDateTime lease, @Param("limit") int limit);

    /** 试探时认领一批：不看下次时刻，取最久没试过的，一批对方总拒绝的数据不会把后面的一直挡住。租约内的不取。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            update data_forward_batch x set next_attempt_at = #{lease}, last_attempt_at = #{now}
             where x.id in (
                   select id from data_forward_batch
                    where forward_id = #{id} and status = 'PENDING' and expires_at > #{now}
                      and (last_attempt_at is null or last_attempt_at <= #{idleBefore})
                    order by last_attempt_at nulls first, id limit 1 for update skip locked)
            returning x.*
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<ForwardBatch> claimProbe(@Param("id") long id, @Param("now") OffsetDateTime now,
                                  @Param("lease") OffsetDateTime lease, @Param("idleBefore") OffsetDateTime idleBefore);

    /** 小批较多的转发：正在积压、可以合并。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select forward_id from data_forward_batch
             where status = 'PENDING' and body is not null group by forward_id having count(*) >= #{min}
            """)
    @Options(useCache = false)
    List<Long> crowded(@Param("min") int min);

    /** 锁定一段从没发送过的小批，供合并；发送过的不动（编号对应的内容不能变），正被认领的跳过。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select id, body, bytes, records, first_ts, last_ts from data_forward_batch
             where forward_id = #{id} and status = 'PENDING' and body is not null and id > #{after}
               and last_attempt_at is null and records <= #{maxRecords}
             order by id limit #{limit} for update skip locked
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<ForwardBatch> lockSmall(@Param("id") long id, @Param("after") long after, @Param("maxRecords") int maxRecords,
                                 @Param("limit") int limit);

    /** 把合并后的内容写进其中最早的一批（到期时刻保持最早的）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update data_forward_batch set body = #{body}, bytes = #{bytes}, records = #{records}, first_ts = #{firstTs},
                   last_ts = #{lastTs} where id = #{id}
            """)
    int merged(@Param("id") long id, @Param("body") byte[] body, @Param("bytes") int bytes, @Param("records") int records,
               @Param("firstTs") OffsetDateTime firstTs, @Param("lastTs") OffsetDateTime lastTs);

    /** 删除已并入别的批次的行。 */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("<script>delete from data_forward_batch where id in <foreach collection='ids' item='x' open='(' separator=',' close=')'>#{x}</foreach></script>")
    int deleteMerged(@Param("ids") List<Long> ids);

    /** 正文丢失或损坏、发不出去的批次记失败。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update data_forward_batch set status = 'FAILED', body = null, error = 'BODY_LOST', finished_at = #{now}
             where id = #{id} and status = 'PENDING' and next_attempt_at = #{token}
            """)
    int lost(@Param("id") long id, @Param("token") OffsetDateTime token, @Param("now") OffsetDateTime now);

    /** 转发当前的配置（目标与凭据密文等）；已删除或已停用返回 null。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select id, tenant_id, name, type, url, servers, topic, tls, mechanism, username, password_enc, authorization_enc,
                   secret_enc, prev_secret_enc, prev_secret_until, consecutive_failures, probe_at, version
              from data_forward where id = #{id} and enabled
            """)
    @Options(useCache = false)
    DataForward config(@Param("id") long id);

    /** 租户编码。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select code from tenant where id = #{tenantId}")
    String tenantCode(@Param("tenantId") long tenantId);

    /** 送达：清空正文、计入每小时统计。返回 0 表示已失去租约。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            with done as (
                update data_forward_batch
                   set status = 'SENT', body = null, attempts = attempts + 1, error = null, http_status = #{httpStatus},
                       duration_ms = #{durationMs}, finished_at = #{now}
                 where id = #{id} and status = 'PENDING' and next_attempt_at = #{token}
                returning tenant_id, forward_id, records)
            insert into data_forward_stat as s (tenant_id, forward_id, hour, sent)
            select tenant_id, forward_id, date_trunc('hour', #{now}::timestamptz, 'UTC'), records from done
            on conflict (forward_id, hour) do update set sent = s.sent + excluded.sent
            """)
    int sent(@Param("id") long id, @Param("token") OffsetDateTime token, @Param("httpStatus") Integer httpStatus,
             @Param("durationMs") int durationMs, @Param("now") OffsetDateTime now);

    /**
     * 记一次失败：次数加一、推后到 {@code next}。已失败满 {@code maxAttempts} 次而转发的连续失败还不到 {@code breakAfter}
     * （期间有别的发成功过），说明对方只拒绝这一批，记 FAILED；目标整体不可用时不按次数放弃，等恢复或到期。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update data_forward_batch b
               set attempts = b.attempts + 1, error = #{error}, http_status = #{httpStatus}, duration_ms = #{durationMs},
                   next_attempt_at = #{next},
                   status = case when b.attempts + 1 >= #{maxAttempts} and f.probe_at is null
                                      and f.consecutive_failures + 1 < #{breakAfter}
                                 then 'FAILED' else 'PENDING' end,
                   finished_at = case when b.attempts + 1 >= #{maxAttempts} and f.probe_at is null
                                           and f.consecutive_failures + 1 < #{breakAfter}
                                      then #{now}::timestamptz end
              from data_forward f
             where b.id = #{id} and b.status = 'PENDING' and b.next_attempt_at = #{token} and f.id = b.forward_id
            """)
    int fail(@Param("id") long id, @Param("token") OffsetDateTime token, @Param("error") String error,
             @Param("httpStatus") Integer httpStatus, @Param("durationMs") int durationMs,
             @Param("next") OffsetDateTime next, @Param("maxAttempts") int maxAttempts, @Param("breakAfter") int breakAfter,
             @Param("now") OffsetDateTime now);

    /** 没有发出就退回（凭据解不开等），不计次数。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update data_forward_batch set next_attempt_at = #{next}
             where id = #{id} and status = 'PENDING' and next_attempt_at = #{token}
            """)
    int release(@Param("id") long id, @Param("token") OffsetDateTime token, @Param("next") OffsetDateTime next);

    /** 成功一次：清连续失败，结束异常。返回更新前是否异常；已删除返回 null。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            update data_forward f set consecutive_failures = 0, probe_at = null, last_success_at = #{now},
                   last_result_at = #{now}, last_error = null, last_http_status = #{httpStatus}
              from (select id, probe_at from data_forward where id = #{id} for no key update) o
             where f.id = o.id returning o.probe_at is not null
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    Boolean healthy(@Param("id") long id, @Param("now") OffsetDateTime now, @Param("httpStatus") Integer httpStatus);

    /** 恢复后把等着重试的改为立即到期，已试次数最多记 {@code attempts}；从没试过、本就到期的不动，租约内的除外。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update data_forward_batch set next_attempt_at = #{now}, attempts = least(attempts, #{attempts})
             where forward_id = #{id} and status = 'PENDING' and last_attempt_at <= #{idleBefore}
            """)
    int wake(@Param("id") long id, @Param("now") OffsetDateTime now, @Param("idleBefore") OffsetDateTime idleBefore,
             @Param("attempts") int attempts);

    /** 失败一次：连续失败加一，返回新的次数。不是试探时最多加到 {@code breakAfter}（同一轮并发失败不应推迟首次试探）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            update data_forward set consecutive_failures = case when #{probing} then consecutive_failures + 1
                                    else least(consecutive_failures + 1, greatest(consecutive_failures, #{breakAfter})) end,
                   last_result_at = #{now}, last_error = #{error}, last_http_status = #{httpStatus}
             where id = #{id} returning consecutive_failures
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    Integer unhealthy(@Param("id") long id, @Param("now") OffsetDateTime now, @Param("error") String error,
                      @Param("httpStatus") Integer httpStatus, @Param("probing") boolean probing,
                      @Param("breakAfter") int breakAfter);

    /** 转为（或继续）异常，下次试探在 {@code probeAt}；期间已有成功的不改。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update data_forward set probe_at = #{probeAt}, last_error = #{error}
             where id = #{id} and consecutive_failures >= #{failures}
            """)
    int probeLater(@Param("id") long id, @Param("probeAt") OffsetDateTime probeAt, @Param("error") String error,
                   @Param("failures") int failures);

    /** 72 小时仍没送达的记失败，正文保留、可重新发送。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update data_forward_batch set status = 'FAILED', error = 'EXPIRED', finished_at = #{now}
             where status = 'PENDING' and expires_at <= #{now} and next_attempt_at <= #{now}
            """)
    int expire(@Param("now") OffsetDateTime now);

    /** 已停用转发上残留的批次（停用与存档并发时可能漏下）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update data_forward_batch b set status = 'ABANDONED', body = null, error = 'DISABLED', finished_at = #{now}
              from data_forward f where f.id = b.forward_id and not f.enabled and b.status = 'PENDING'
            """)
    int abandonDisabled(@Param("now") OffsetDateTime now);

    /** 占用空间超过上限的转发。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select forward_id as id, coalesce(sum(bytes + 600) filter (where status = 'PENDING'), 0) as pending,
                   sum(bytes + 600) as total
              from data_forward_batch where status in ('PENDING', 'FAILED') and body is not null
             group by forward_id having sum(bytes + 600) > #{cap}
            """)
    @Options(useCache = false)
    List<Usage> overCap(@Param("cap") long cap);

    /** 清理失败批次的正文，只留最新的、合计不超过 {@code keep} 字节的；记录保留。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update data_forward_batch set body = null
             where status = 'FAILED'
               and id in (select id from (select id, sum(bytes + 600) over (order by id desc) as used from data_forward_batch
                                           where forward_id = #{id} and status = 'FAILED' and body is not null) r
                           where r.used > #{keep})
            """)
    int dropFailedBodies(@Param("id") long id, @Param("keep") long keep);

    /** 丢弃最早的积压，只留最新的、合计不超过 {@code keep} 字节的；正在发送的（租约内）留给发送结果。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update data_forward_batch set status = 'FAILED', body = null, error = 'BACKLOG', finished_at = #{now}
             where status = 'PENDING' and (last_attempt_at is null or last_attempt_at <= #{idleBefore})
               and id in (select id from (select id, sum(bytes + 600) over (order by id desc) as used from data_forward_batch
                                           where forward_id = #{id} and status = 'PENDING' and body is not null) r
                           where r.used > #{keep})
            """)
    int dropBacklog(@Param("id") long id, @Param("keep") long keep, @Param("now") OffsetDateTime now,
                    @Param("idleBefore") OffsetDateTime idleBefore);

    /** 删除过期的记录：没有数据的（送达、放弃、已清理）早于 {@code sentBefore}，数据还在的早于 {@code otherBefore}；每次最多 limit 条。 */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("""
            delete from data_forward_batch where id in (
                   select id from data_forward_batch
                    where finished_at < #{sentBefore} and (body is null or finished_at < #{otherBefore}) limit #{limit})
            """)
    int purge(@Param("sentBefore") OffsetDateTime sentBefore, @Param("otherBefore") OffsetDateTime otherBefore,
              @Param("limit") int limit);

    /** 删除过期的每小时统计。 */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("delete from data_forward_stat where hour < #{before}")
    int purgeStats(@Param("before") OffsetDateTime before);

    /** 积压总条数（指标）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select coalesce(sum(records), 0) from data_forward_batch where status = 'PENDING'")
    @Options(useCache = false)
    long pendingRecords();

    /** 异常的转发数（指标）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select count(*) from data_forward where enabled and probe_at is not null")
    @Options(useCache = false)
    long abnormalCount();
}
