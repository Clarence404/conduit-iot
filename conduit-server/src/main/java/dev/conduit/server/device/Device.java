package dev.conduit.server.device;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 设备实体（表 device，带 tenant_id）：归属于某个产品，凭 deviceKey + 设备密钥接入 MQTT。
 * 数据库只存密钥的哈希与盐，明文密钥仅在创建或重置时返回一次。status 为 ENABLED、DISABLED（禁用后无法接入）
 * 或 RETIRED（V0.4-B 退役，不可逆）。
 * <p>V0.4-B 在线轮换期间另有待生效密钥（pendingSecretHash / pendingSecretSalt / pendingRotationId 三者同空同不空，
 * 数据库约束保证）：设备第一次用它通过鉴权时提升为当前密钥。这些列只经显式的 UPDATE 语句改写，不经 updateById。
 */
@Data
@TableName("device")
public class Device {
    public static final String ENABLED = "ENABLED";
    public static final String DISABLED = "DISABLED";
    /** 已退役：不可逆，鉴权拒绝（device_retired），当前密钥哈希为不可匹配的占位值。 */
    public static final String RETIRED = "RETIRED";

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long productId;
    private Long siteId;
    private Long assetId;
    private String deviceKey;
    private String name;
    private String secretHash;
    private String secretSalt;
    private String status;
    /** 待生效密钥的哈希（在线轮换中），没有进行中的轮换时为 null。 */
    private String pendingSecretHash;
    private String pendingSecretSalt;
    /** 待生效密钥所属的轮换 id（r- + ULID）。 */
    private String pendingRotationId;
    /** 当前密钥生效时刻：创建、导入、重置、轮换完成时写。 */
    private OffsetDateTime secretUpdatedAt;
    private OffsetDateTime retiredAt;
    private String retiredByName;
    /** 设备最近一次 inform 上报的固件版本，未上报为 null（V0.4-C）。 */
    private String firmwareVersion;
    /** 固件版本最近一次变化的时刻；同版本的重复 inform 不写。 */
    private OffsetDateTime firmwareChangedAt;
    /** 所属网关的设备 id（V0.4-D）；直连设备为 null，网关设备被删除时由外键置空。 */
    private Long gatewayDeviceId;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}
