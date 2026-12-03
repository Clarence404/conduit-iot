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
     * 查询需要（重新）下发的影子：{@code acked_version < version}、未拒绝当前版本，且从未下发过，或距上次下发已超过退避。
     * 退避为 {@code min(30 秒 × 2^(send_attempts-1), 600 秒)}。在线过滤由调用方经 Redis 在线状态完成。
     * 按上次下发时间从早到晚（从未下发的最先）返回，最多 limit 条。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select s.tenant_id as tenantId, s.device_id as deviceId, d.device_key as deviceKey,
                   p.product_key as productKey, s.version as version, s.send_attempts as sendAttempts
              from device_shadow s
              join device d on d.id = s.device_id and d.tenant_id = s.tenant_id
              join product p on p.id = d.product_id and p.tenant_id = d.tenant_id
             where s.acked_version < s.version
               and s.rejected_version is distinct from s.version
               and (s.last_sent_at is null
                    or s.last_sent_at + make_interval(secs => least(30 * power(2, least(greatest(s.send_attempts - 1, 0), 10)), 600))
                       <= #{now})
             order by s.last_sent_at asc nulls first
             limit #{limit}
            """)
    List<DueShadow> findDue(@Param("now") Instant now, @Param("limit") int limit);
}
