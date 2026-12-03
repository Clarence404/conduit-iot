package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;

/**
 * 系统模式下跨租户查找「到期需要重发」的设备影子（ShadowSweeper 专用，须经
 * {@code TenantContext.callAsSystemQuietly} 调用）。只读查询；认领重发由租户内的条件 UPDATE（markSent）完成，
 * 多个 server 实例并行扫描也安全。
 */
@Mapper
public interface ShadowSweepMapper {

    /**
     * 一台到期设备影子的最小信息：定位租户与设备所需的键、当前版本与已下发次数。
     *
     * @param tenantId     租户 id
     * @param deviceId     设备 id
     * @param deviceKey    设备 Key
     * @param productKey   产品 Key
     * @param version      影子当前版本
     * @param sendAttempts 当前版本已下发次数
     */
    record DueShadow(long tenantId, long deviceId, String deviceKey, String productKey, long version,
                     int sendAttempts) {
    }

    /**
     * 按设备 id 分页查询需要（重新）下发的影子：设备已启用、所属租户为 ACTIVE，{@code acked_version < version}、未拒绝当前版本，
     * 且从未下发过，或距上次下发已超过退避。停用设备与停用租户的影子不下发，重新启用后照常补发。
     * 退避为 {@code min(base × 2^(send_attempts-1), cap)}（指数截到 {@code ShadowProperties.MAX_EXPONENT}，与 Java 一致）。
     * 在线过滤由调用方经 Redis 在线状态完成。
     * <p>为什么按 device_id 分页而不是按上次下发时间：离线设备不会被下发，last_sent_at 不变，按时间排序时它们会永远占据每轮的前几百行，
     * 在线设备反而轮不到；按 id 的游标逐轮推进、到头回绕，每行都会被看到。
     *
     * @param now     当前时刻
     * @param base    第一次下发后的退避（秒，可带小数）
     * @param cap     退避上限（秒）
     * @param afterId 只返回 device_id 大于它的行（0 从头开始）
     * @param limit   最多返回的行数；按 device_id 升序
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select s.tenant_id as tenantId, s.device_id as deviceId, d.device_key as deviceKey,
                   p.product_key as productKey, s.version as version, s.send_attempts as sendAttempts
              from device_shadow s
              join device d on d.id = s.device_id and d.tenant_id = s.tenant_id
              join product p on p.id = d.product_id and p.tenant_id = d.tenant_id
              join tenant t on t.id = s.tenant_id
             where s.acked_version < s.version
               and d.status = 'ENABLED'
               and t.status = 'ACTIVE'
               and s.rejected_version is distinct from s.version
               and s.device_id > #{afterId}
               and (s.last_sent_at is null
                    or s.last_sent_at + make_interval(secs => least(#{base} * power(2, least(greatest(s.send_attempts - 1, 0), 30)), #{cap}))
                       <= #{now})
             order by s.device_id
             limit #{limit}
            """)
    List<DueShadow> findDue(@Param("now") Instant now, @Param("base") double base, @Param("cap") double cap,
                            @Param("afterId") long afterId, @Param("limit") int limit);

    /**
     * 下发前的复查：设备仍存在且已启用、所属租户仍为 ACTIVE（findDue 与下发之间设备或租户可能刚被停用）。按主键查找，开销很小。
     *
     * @param tenantId 租户 id
     * @param deviceId 设备 id
     * @return 可以下发时为 true
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select exists(select 1 from device d join tenant t on t.id = d.tenant_id
                           where d.id = #{deviceId} and d.tenant_id = #{tenantId}
                             and d.status = 'ENABLED' and t.status = 'ACTIVE')
            """)
    boolean isSendable(@Param("tenantId") long tenantId, @Param("deviceId") long deviceId);
}
