package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import dev.conduit.server.alarm.AlarmNotificationEntity;
import lombok.Data;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 系统模式下跨租户的告警通知发件箱访问（{@code AlarmNotificationSender} 专用，须经
 * {@code TenantContext.callAsSystemQuietly("alarm-notify", …)} 调用）。
 *
 * <p>状态改写一律带 {@code status = 'PENDING'} 条件，多实例并行时只有一处生效；改写认领到的行时另带租约条件
 * {@code next_attempt_at = #{lease}}（认领时写入的租约截止时刻即认领令牌）：租约过期后被别的实例重新认领的行，
 * 原持有者的结果写不进去。合并邮件（DIGEST）靠部分唯一索引
 * {@code uq_alarm_notification_digest}（每（规则，设备）最多一封 PENDING）去重。被合并的行（MERGED）以 {@code sent_at}
 * 记「已在哪封合并邮件里报告」：为空表示尚未报告，合并邮件发出时写入该邮件的发出时刻。
 *
 * <p>指派邮件行（{@code event = ASSIGNED}，V0.6-B）{@code rule_id} 为空、本就不会被按（规则，设备）的查询选中；
 * 合并相关的查询（上一封、更早的待发、吸收、未报告、记已报告）仍另外显式排除 {@code ASSIGNED}（纵深防御）。
 */
@Mapper
public interface AlarmNotifyMapper {

    /**
     * 合并邮件用到的告警事实（告警、设备、产品、站点一次关联）。
     */
    @Data
    class FactsRow {
        private Long alarmId;
        private Long tenantId;
        private String severity;
        private String ruleName;
        private String deviceName;
        private String deviceKey;
        private String productName;
        private String siteName;
        private String timezone;
        private String status;
        private OffsetDateTime closedAt;
        private OffsetDateTime openedAt;
        private String openValue;
        private String openMessage;
        private OffsetDateTime recoveredAt;
        private String recoverValue;
        private String recoverReason;
    }

    /**
     * 认领：以 {@code for update skip locked} 取到期的 PENDING 行（最多 limit 条，按下次尝试时刻、id），并在同一条语句里把
     * 下次尝试时刻推到 {@code leaseUntil}（租约）后返回。语句自动提交，发送在事务之外进行；进程在发送途中退出时，
     * 租约到期后由任一实例重新认领（至多再发一次）。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            with c as (
              select id from alarm_notification
               where status = 'PENDING' and next_attempt_at <= #{now}
               order by next_attempt_at, id
               limit #{limit}
               for update skip locked
            )
            update alarm_notification n set next_attempt_at = #{leaseUntil}
              from c where n.id = c.id
            returning n.*
            """)
    List<AlarmNotificationEntity> claim(@Param("now") OffsetDateTime now, @Param("leaseUntil") OffsetDateTime leaseUntil,
                                        @Param("limit") int limit);

    /** 同一（规则，设备）最近一封已发出（SENT，含合并邮件与「无收件人」）的发出时刻；没有为 null。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select max(sent_at) from alarm_notification
             where rule_id = #{ruleId} and device_id = #{deviceId} and status = 'SENT' and event <> 'ASSIGNED'
            """)
    OffsetDateTime lastSent(@Param("ruleId") long ruleId, @Param("deviceId") long deviceId);

    /** 同一（规则，设备）比 id 更早、仍待发的开启 / 恢复通知条数（正在发送或退避重试中）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select count(*) from alarm_notification
             where rule_id = #{ruleId} and device_id = #{deviceId} and status = 'PENDING'
               and event not in ('DIGEST', 'ASSIGNED') and id < #{id}
            """)
    int countOlderPending(@Param("ruleId") long ruleId, @Param("deviceId") long deviceId, @Param("id") long id);

    /** 同一（规则，设备）是否已有待发的合并邮件。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select count(*) from alarm_notification
             where rule_id = #{ruleId} and device_id = #{deviceId} and status = 'PENDING' and event = 'DIGEST'
            """)
    int countPendingDigest(@Param("ruleId") long ruleId, @Param("deviceId") long deviceId);

    /** 把一行仍由本次认领持有的待发通知标为 MERGED（尚未报告，sent_at 为空）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update alarm_notification set status = 'MERGED', sent_at = null
             where id = #{id} and status = 'PENDING' and next_attempt_at = #{lease}
            """)
    int markMerged(@Param("id") long id, @Param("lease") OffsetDateTime lease);

    /**
     * 保证该（规则，设备）有一封 PENDING 的合并邮件，排在 {@code dueAt}。已有时不改它的时刻，只把关联告警改为最新合并进来的那条；
     * 用 {@code do update} 而不是 {@code do nothing}：要锁住已有的合并邮件行直到本事务提交，使并发发送该合并邮件的
     * 收尾（先改该行）等本事务提交后再检查「有没有漏报的合并行」。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Insert("""
            insert into alarm_notification (tenant_id, alarm_id, rule_id, device_id, event, status, attempts, next_attempt_at)
            values (#{tenantId}, #{alarmId}, #{ruleId}, #{deviceId}, 'DIGEST', 'PENDING', 0, #{dueAt})
            on conflict (rule_id, device_id) where event = 'DIGEST' and status = 'PENDING'
            do update set alarm_id = excluded.alarm_id
            """)
    int ensureDigest(@Param("tenantId") long tenantId, @Param("alarmId") long alarmId, @Param("ruleId") long ruleId,
                     @Param("deviceId") long deviceId, @Param("dueAt") OffsetDateTime dueAt);

    /** 仍持有租约时记为已发出（尝试次数 +1）；{@code lastError} 为 null 或 {@code NO_RECIPIENTS}。返回 0 表示已失去租约。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update alarm_notification
               set status = 'SENT', sent_at = #{sentAt}, attempts = attempts + 1, last_error = #{lastError}
             where id = #{id} and status = 'PENDING' and next_attempt_at = #{lease}
            """)
    int markSent(@Param("id") long id, @Param("lease") OffsetDateTime lease, @Param("sentAt") OffsetDateTime sentAt,
                 @Param("lastError") String lastError);

    /**
     * 仍持有租约时记一次失败：尝试次数以库中值 +1；达到 {@code maxAttempts} 记 FAILED，否则 PENDING 并按库中次数退避
     * （{@code base × 2^(新次数−1)}，封顶 {@code max}）。
     *
     * @return 记录后的尝试次数；已失去租约（未改动）时为 null
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            update alarm_notification
               set attempts = attempts + 1,
                   status = case when attempts + 1 >= #{maxAttempts} then 'FAILED' else 'PENDING' end,
                   next_attempt_at = case when attempts + 1 >= #{maxAttempts} then #{now}::timestamptz
                       else #{now}::timestamptz
                            + least(#{baseSeconds} * power(2, attempts), #{maxSeconds}) * interval '1 second' end,
                   last_error = #{lastError}
             where id = #{id} and status = 'PENDING' and next_attempt_at = #{lease}
            returning attempts
            """)
    Integer markAttemptFailed(@Param("id") long id, @Param("lease") OffsetDateTime lease,
                              @Param("now") OffsetDateTime now, @Param("maxAttempts") int maxAttempts,
                              @Param("baseSeconds") long baseSeconds, @Param("maxSeconds") long maxSeconds,
                              @Param("lastError") String lastError);

    /** 仍持有租约时改下次尝试时刻（合并窗口未到时推后合并邮件，不计尝试次数）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update alarm_notification set next_attempt_at = #{at}
             where id = #{id} and status = 'PENDING' and next_attempt_at = #{lease}
            """)
    int reschedule(@Param("id") long id, @Param("lease") OffsetDateTime lease, @Param("at") OffsetDateTime at);

    /** 释放本次认领中还没处理的行（仍持有租约的才改），下次尝试时刻改为 {@code now}，任一实例随即可再认领。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            <script>
            update alarm_notification set next_attempt_at = #{now}
             where status = 'PENDING' and next_attempt_at = #{lease} and id in
             <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int release(@Param("ids") List<Long> ids, @Param("lease") OffsetDateTime lease, @Param("now") OffsetDateTime now);

    /**
     * 合并邮件发送前吸收同一（规则，设备）正在退避重试的开启 / 恢复通知（已至少失败过一次）：它们的内容已过时，
     * 由合并邮件报告最终状态，避免 SMTP 恢复后先收到过时的单封邮件。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update alarm_notification set status = 'MERGED', sent_at = null
             where rule_id = #{ruleId} and device_id = #{deviceId} and status = 'PENDING'
               and event not in ('DIGEST', 'ASSIGNED') and attempts > 0
            """)
    int absorbRetrying(@Param("ruleId") long ruleId, @Param("deviceId") long deviceId);

    /** 同一（规则，设备）尚未在任何合并邮件里报告的 MERGED 行（只取 id 与 event、created_at）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select id, event, created_at from alarm_notification
             where rule_id = #{ruleId} and device_id = #{deviceId} and status = 'MERGED' and sent_at is null
               and event not in ('DIGEST', 'ASSIGNED')
             order by id
            """)
    List<AlarmNotificationEntity> unreported(@Param("ruleId") long ruleId, @Param("deviceId") long deviceId);

    /** 记这些 MERGED 行已在发出时刻为 {@code sentAt} 的合并邮件里报告。 */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            <script>
            update alarm_notification set sent_at = #{sentAt}
             where status = 'MERGED' and sent_at is null and event != 'ASSIGNED' and id in
             <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int markReported(@Param("ids") List<Long> ids, @Param("sentAt") OffsetDateTime sentAt);

    /** 删除一封仍由本次认领持有、没有可报告内容的 PENDING 合并邮件。 */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("""
            delete from alarm_notification
             where id = #{id} and status = 'PENDING' and event = 'DIGEST' and next_attempt_at = #{lease}
            """)
    int deleteDigest(@Param("id") long id, @Param("lease") OffsetDateTime lease);

    /** 该（规则，设备）最新的一条告警 id；没有为 null。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select max(id) from alarm where rule_id = #{ruleId} and device_id = #{deviceId}")
    Long latestAlarm(@Param("ruleId") long ruleId, @Param("deviceId") long deviceId);

    /** 告警事实；告警已删除（设备删除级联）时为 null。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select a.id as alarm_id, a.tenant_id, a.severity, a.rule_name, d.name as device_name, d.device_key,
                   p.name as product_name, s.name as site_name, s.timezone, a.status, a.closed_at, a.opened_at,
                   a.open_value, a.open_message, a.recovered_at, a.recover_value, a.recover_reason
              from alarm a
              join device d on d.tenant_id = a.tenant_id and d.id = a.device_id
              join product p on p.tenant_id = a.tenant_id and p.id = a.product_id
              left join site s on s.tenant_id = d.tenant_id and s.id = d.site_id
             where a.id = #{alarmId}
            """)
    FactsRow facts(@Param("alarmId") long alarmId);

    /** 规则另填的邮箱；规则已删除时为空列表。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select unnest(extra_emails) from alarm_rule where id = #{ruleId}")
    List<String> extraEmails(@Param("ruleId") long ruleId);

    /**
     * 规则创建人保存的界面语言（另填邮箱的邮件语言跟随他）。按用户名快照查账号，只认本租户用户与平台管理员（代入时创建）；
     * 规则或账号已删除、从没选过语言时为 null（中文）。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select u.locale from alarm_rule r
              join app_user u on u.username = r.created_by_name and (u.tenant_id = r.tenant_id or u.tenant_id is null)
             where r.id = #{ruleId}
            """)
    String ruleCreatorLocale(@Param("ruleId") long ruleId);
}
