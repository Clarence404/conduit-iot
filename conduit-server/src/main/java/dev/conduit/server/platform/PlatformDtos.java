package dev.conduit.server.platform;

import dev.conduit.server.metrics.ThroughputSampler.ThroughputView;
import dev.conduit.server.overview.HomeDtos.Uplink;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.OffsetDateTime;
import java.util.List;

/** 平台接口（/api/v1/platform/**）的请求与响应对象集合。在线数在 Redis 不可用时为 null。 */
public final class PlatformDtos {

    private PlatformDtos() {
    }

    /** 设备最多的租户中的一项。 */
    public record TenantStat(String code, String name, int deviceCount, Integer onlineCount) {
    }

    /**
     * 平台概况。
     *
     * @param userCount  租户用户总数（不含平台管理员）
     * @param topTenants 设备数最多的 5 个租户（设备数降序，相同时按编码）
     * @param throughput 本进程的入库吞吐，重启归零；速率在采样不足时为 null
     */
    public record PlatformOverview(int tenantCount, int activeTenantCount, int disabledTenantCount, int userCount,
                                   int productCount, int deviceCount, Integer onlineCount,
                                   List<TenantStat> topTenants, ThroughputView throughput) {
    }

    /**
     * 平台首页状态。某一项读不到时为 null，不用 0 代替。
     *
     * @param tenants      设备最多的 8 个租户
     * @param deadLastHour 最近 1 小时没能入库的数据条数
     */
    public record PlatformStatus(Totals totals, Health health, List<TenantAttention> attention, List<TenantStatus> tenants,
                                 Uplink uplink, Integer deadLastHour) {
    }

    /**
     * 总数。
     *
     * @param ingestTps 最近 60 秒平均每秒入库条数，采样不足时为 null
     * @param peakTps   最近 24 小时内的最高值，未知时为 null
     */
    public record Totals(int tenants, int activeTenants, int devices, int enabledDevices, Integer online,
                         Double ingestTps, Double peakTps) {
    }

    /**
     * 系统状态。
     *
     * @param streams        规则引擎的流条数
     * @param runningStreams 有实例在处理的流条数
     * @param lagMs          处理延迟最大的一条流落后多少毫秒
     * @param rollupPending  已经结束、还没有算好小时汇总的天数；关闭汇总时为 0
     * @param failingPushes  处于异常状态的事件推送与数据转发个数
     */
    public record Health(Integer streams, Integer runningStreams, Long lagMs, int rollupPending, long failingPushes) {
    }

    /** 需要关注的原因：有紧急告警、大量设备离线、还没有设备。 */
    public enum AttentionReason { CRITICAL_ALARMS, DEVICES_OFFLINE, NO_DEVICES }

    /** 需要关注的租户；{@code count} 为紧急告警数或离线设备数，没有设备时为 0。 */
    public record TenantAttention(String code, String name, AttentionReason reason, long count) {
    }

    /** 一个租户的概况；{@code active} 为是否启用。 */
    public record TenantStatus(String code, String name, boolean active, int deviceCount, int enabledCount,
                               Integer onlineCount, Long uplinkToday, long activeAlarms, long criticalAlarms) {
    }

    /**
     * 租户列表项与详情。
     *
     * @param status     ACTIVE 或 DISABLED
     * @param adminCount 租户管理员数（含已禁用）
     */
    public record TenantView(String code, String name, String status, int adminCount, int userCount,
                             int productCount, int deviceCount, Integer onlineCount, OffsetDateTime createdAt) {
    }

    /** 新租户的首个管理员（首次登录须修改密码）。 */
    public record AdminAccount(@NotBlank(message = "{validation.notBlank}") String username, String displayName, @NotBlank(message = "{validation.notBlank}") String password) {
    }

    /** 新建租户：编码、名称与首个管理员，同一事务创建。 */
    public record CreateTenantRequest(@NotBlank(message = "{validation.notBlank}") String code, @NotBlank(message = "{validation.notBlank}") String name,
                                      @Valid @NotNull(message = "{validation.notNull}") AdminAccount admin) {
    }

    /** 修改租户名称（编码不可修改）。 */
    public record UpdateTenantRequest(@NotBlank(message = "{validation.notBlank}") String name) {
    }
}
