package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;

/** {@link AlarmEntity} 的 MyBatis-Plus Mapper，受租户拦截器过滤（只见当前租户的行）。 */
@Mapper
public interface AlarmMapper extends BaseMapper<AlarmEntity> {

    /**
     * 插入一条 ACTIVE 告警；同一（规则，设备）已有活跃告警（部分唯一索引）时什么也不做，{@code id} 保持为空。
     * 规则运行时的副作用事务里不得让唯一约束抛 {@code DuplicateKeyException}（会被当作「已做过」整体回滚，连键行也丢），
     * 所以这里用 {@code ON CONFLICT DO NOTHING} 兜住与他处并发开启的极端情况。
     *
     * @return 影响行数：1 = 已插入（{@code a.id} 已回填），0 = 已有活跃告警
     */
    @Insert("""
            insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                               opened_at, open_value, open_message)
            values (#{tenantId}, #{ruleId}, #{ruleName}, #{ruleType}, #{severity}, #{productId}, #{deviceId}, 'ACTIVE',
                    #{openedAt}, #{openValue}, #{openMessage})
            on conflict do nothing
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insertActiveIfAbsent(AlarmEntity a);

    /**
     * 把仍为 ACTIVE 的告警记为已恢复；已确认的同时写关闭时刻（恢复与确认中较晚的）。单条语句完成，
     * 与并发的确认操作在行锁上串行，不会出现「读到未确认、随后被确认」而漏写关闭时刻。
     *
     * @return 影响行数：0 = 告警已不是 ACTIVE（如被清理任务恢复）
     */
    @Update("""
            update alarm
               set status = 'RECOVERED', recovered_at = #{at}, recover_value = #{value}, recover_reason = #{reason},
                   closed_at = case when acked_at is null then null else greatest(acked_at, #{at}) end
             where id = #{id} and status = 'ACTIVE'
            """)
    int recoverActive(@Param("id") long id, @Param("at") OffsetDateTime at, @Param("value") String value,
                      @Param("reason") String reason);

    /**
     * 确认告警：只改尚未确认的行；已恢复的同时写关闭时刻（恢复与确认中较晚的）。单条语句完成，与并发的恢复
     * （{@link #recoverActive}，对已确认的写关闭时刻）在行锁上串行：无论谁先，最终已恢复且已确认的告警都已关闭。
     *
     * @return 影响行数：0 = 告警已被确认（或不存在 / 不在当前租户）
     */
    @Update("""
            update alarm
               set acked_at = #{at}, acked_by_name = #{by}, ack_note = #{note},
                   closed_at = case when status = 'RECOVERED' then greatest(recovered_at, #{at}) else null end
             where id = #{id} and acked_at is null
            """)
    int acknowledge(@Param("id") long id, @Param("at") OffsetDateTime at, @Param("by") String by,
                    @Param("note") String note);
}
