package dev.conduit.server.device;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import dev.conduit.server.tenant.Tenant;
import org.apache.ibatis.annotations.AutomapConstructor;

/**
 * 鉴权与流水线需要的设备身份（含所属租户的状态），跨租户查询，缓存在 conduit:auth:v2:{deviceKey}（5 分钟）。
 * <p>V0.4-B 起<b>只存密钥的校验值</b> {@code hex(SHA-256(哈希))}，从不存哈希本身：轮换下发的新密钥用「当前哈希」派生的对称密钥加密，
 * 只拿到 Redis 的人不能由校验值反推哈希。待生效密钥（在线轮换中）同理只存校验值，另带盐与轮换 id。
 * 升级前写入的旧条目含 {@code secretHash}、没有 {@code secretVerifier}，反序列化后校验值为 null，由
 * {@link DeviceIdentityCache} 按未命中处理并回源改写（未知字段忽略）。
 * tenantStatus 为 V0.2-C 新增，null 按租户启用处理。
 *
 * @param deviceId          设备 id（7 参构造的旧调用方为 null）
 * @param secretVerifier    当前密钥哈希的校验值
 * @param pendingVerifier   待生效密钥哈希的校验值；没有进行中的轮换时与 pendingSalt、pendingRotationId 同为 null
 * @param pendingRotationId 待生效密钥所属的轮换 id，提升时据此在库中复核
 * @param gatewayDeviceId   所属网关的设备 id（V0.4-D），直连设备为 null；server 逐条校验经网关上报的子设备绑定关系时使用，
 *                         绑定变化提交后清缓存；V0.4-D 之前写入的缓存条目没有该字段，读出为 null
 * @param httpOfflineMinutes 用 HTTP 上报时多久没有上报算离线（产品设置，V1.1-A）；旧缓存条目为 null，按缺省 10 分钟。
 *                         产品改了设置后最长一个缓存周期（5 分钟）生效
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DeviceIdentity(Long deviceId, String deviceKey, long tenantId, String status,
                             String secretVerifier, String secretSalt, String productKey, String tenantStatus,
                             String pendingVerifier, String pendingSalt, String pendingRotationId,
                             Long gatewayDeviceId, Integer httpOfflineMinutes) {

    /** 产品没有设置时，多久没有 HTTP 上报算离线。 */
    public static final int DEFAULT_HTTP_OFFLINE_MINUTES = 10;

    /** 规范构造器；MyBatis 按列名映射到它（类里有多个构造器时必须标注）。 */
    @AutomapConstructor
    public DeviceIdentity {
    }

    /** V1.1-A 之前的 12 参构造（HTTP 离线时长取缺省值）。 */
    public DeviceIdentity(Long deviceId, String deviceKey, long tenantId, String status,
                          String secretVerifier, String secretSalt, String productKey, String tenantStatus,
                          String pendingVerifier, String pendingSalt, String pendingRotationId, Long gatewayDeviceId) {
        this(deviceId, deviceKey, tenantId, status, secretVerifier, secretSalt, productKey, tenantStatus,
                pendingVerifier, pendingSalt, pendingRotationId, gatewayDeviceId, null);
    }

    /** V0.4-D 之前的 11 参构造（不带网关 id，直连）。 */
    public DeviceIdentity(Long deviceId, String deviceKey, long tenantId, String status,
                          String secretVerifier, String secretSalt, String productKey, String tenantStatus,
                          String pendingVerifier, String pendingSalt, String pendingRotationId) {
        this(deviceId, deviceKey, tenantId, status, secretVerifier, secretSalt, productKey, tenantStatus,
                pendingVerifier, pendingSalt, pendingRotationId, null, null);
    }

    /**
     * 兼容构造：没有设备 id 与待生效密钥（测试与旧调用方）。第 4 个参数是校验值而不是哈希。
     */
    public DeviceIdentity(String deviceKey, long tenantId, String status, String secretVerifier, String secretSalt,
                          String productKey, String tenantStatus) {
        this(null, deviceKey, tenantId, status, secretVerifier, secretSalt, productKey, tenantStatus,
                null, null, null, null, null);
    }

    /** 用 HTTP 上报时，多少毫秒没有新的上报算离线。 */
    public long httpOfflineMillis() {
        return 60_000L * (httpOfflineMinutes == null ? DEFAULT_HTTP_OFFLINE_MINUTES : httpOfflineMinutes);
    }

    /**
     * 设备是否处于启用状态；禁用或退役的设备不应通过鉴权，其上报也不应被处理。
     */
    public boolean enabled() {
        return Device.ENABLED.equals(status);
    }

    /** 设备是否已退役；鉴权在判断停用之前先判断退役（原因 device_retired）。 */
    public boolean retired() {
        return Device.RETIRED.equals(status);
    }

    /** 是否有待生效密钥（在线轮换进行中）。 */
    public boolean hasPending() {
        return pendingVerifier != null && pendingSalt != null && pendingRotationId != null;
    }

    /**
     * 所属租户是否启用；停用租户的设备不能接入，已连接设备的上报进 TENANT_DISABLED 死信。null（旧缓存条目）视为启用。
     */
    public boolean tenantActive() {
        return !Tenant.DISABLED.equals(tenantStatus);
    }
}
