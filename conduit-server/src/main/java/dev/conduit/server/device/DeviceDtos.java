package dev.conduit.server.device;

import dev.conduit.server.credential.CredentialDtos.ActiveRotationView;
import dev.conduit.server.ota.OtaDtos.ActiveUpgradeView;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 设备接口的请求与响应对象集合。
 */
public final class DeviceDtos {

    private DeviceDtos() {
    }

    /** 创建设备请求：站点为空时归入系统默认站点；assetCode 非空时必须属于所选站点。 */
    public record CreateDeviceRequest(@NotBlank String productKey, @NotBlank @Size(max = 128) String name,
                                      String siteCode, String assetCode) {
    }

    /** 更新设备请求：新名称与状态（ENABLED / DISABLED）。 */
    public record UpdateDeviceRequest(@NotBlank @Size(max = 128) String name,
                                      @NotBlank @Pattern(regexp = "ENABLED|DISABLED") String status) {
    }

    /**
     * 设备响应视图。
     * @param online 是否在线（来自 Redis 在线状态）
     * @param lastReportAt 最近一次上报时间（毫秒），从未上报为 null
     * @param secretUpdatedAt 当前密钥生效时刻（创建、导入、重置、轮换完成时写；V0.4-B）
     * @param activeRotation 进行中的在线轮换（PENDING / ACKED），没有为 null（V0.4-B）
     * @param firmwareVersion 设备最近上报的固件版本，未上报为 null（V0.4-C）
     * @param firmwareChangedAt 固件版本最近一次变化的时刻（V0.4-C）
     * @param activeUpgrade 进行中的固件升级（NOTIFIED / IN_PROGRESS），没有为 null（V0.4-C）
     * @param gatewayKey 所属网关的 deviceKey，直连设备为 null（V0.4-D；网关不在调用者范围内时同样为 null）
     * @param gatewayName 所属网关的名称，同 gatewayKey
     * @param onlineVia 在线来源：{@code direct}（设备自己连 MQTT）或 {@code gateway:{网关 deviceKey}}（经网关）；离线或没有在线记录为 null；经网关但网关不在调用者授权范围内时只返回 {@code gateway}（不含 Key，与 gatewayKey 为 null 一致）（V0.4-D）
     * @param hasGateway 是否绑定了网关（V0.4-D 终审）：<b>不按授权范围过滤</b>，使界面能区分「直连」与「经网关但网关不在调用者范围内」
     *                   （后者 gatewayKey / gatewayName 为 null、hasGateway 为 true）；只透露有无绑定，不透露网关身份
     * @param siteCode 所属站点编码（V0.6-A）；站点不在调用者当前权限的可见范围内时为 null
     * @param siteName 所属站点名称（V0.6-A），同 siteCode
     * @param assetCode 所挂资产编码（V0.6-A）；直接挂在站点上的设备为 null
     * @param assetName 所挂资产名称（V0.6-A），同 assetCode
     */
    public record DeviceView(String deviceKey, String name, String productKey, String status,
                             boolean online, Long lastReportAt, OffsetDateTime createdAt, java.util.Set<String> permissions,
                             OffsetDateTime secretUpdatedAt, ActiveRotationView activeRotation,
                             String firmwareVersion, OffsetDateTime firmwareChangedAt,
                             ActiveUpgradeView activeUpgrade,
                             String gatewayKey, String gatewayName, String onlineVia, boolean hasGateway,
                             String siteCode, String siteName, String assetCode, String assetName) {

        /** V0.6-A 之前的构造（不带站点与资产）。 */
        public DeviceView(String deviceKey, String name, String productKey, String status,
                          boolean online, Long lastReportAt, OffsetDateTime createdAt, java.util.Set<String> permissions,
                          OffsetDateTime secretUpdatedAt, ActiveRotationView activeRotation,
                          String firmwareVersion, OffsetDateTime firmwareChangedAt,
                          ActiveUpgradeView activeUpgrade,
                          String gatewayKey, String gatewayName, String onlineVia, boolean hasGateway) {
            this(deviceKey, name, productKey, status, online, lastReportAt, createdAt, permissions, secretUpdatedAt,
                    activeRotation, firmwareVersion, firmwareChangedAt, activeUpgrade, gatewayKey, gatewayName, onlineVia,
                    hasGateway, null, null, null, null);
        }

        /** 不带 hasGateway 的构造：按 gatewayKey 是否为空推断（调用方没有范围外网关的情况）。 */
        public DeviceView(String deviceKey, String name, String productKey, String status,
                          boolean online, Long lastReportAt, OffsetDateTime createdAt, java.util.Set<String> permissions,
                          OffsetDateTime secretUpdatedAt, ActiveRotationView activeRotation,
                          String firmwareVersion, OffsetDateTime firmwareChangedAt,
                          ActiveUpgradeView activeUpgrade, String gatewayKey, String gatewayName, String onlineVia) {
            this(deviceKey, name, productKey, status, online, lastReportAt, createdAt, permissions, secretUpdatedAt,
                    activeRotation, firmwareVersion, firmwareChangedAt, activeUpgrade, gatewayKey, gatewayName, onlineVia,
                    gatewayKey != null);
        }

        /** 不带在线来源的构造（网关信息之后加入 onlineVia 前的形态）。 */
        public DeviceView(String deviceKey, String name, String productKey, String status,
                          boolean online, Long lastReportAt, OffsetDateTime createdAt, java.util.Set<String> permissions,
                          OffsetDateTime secretUpdatedAt, ActiveRotationView activeRotation,
                          String firmwareVersion, OffsetDateTime firmwareChangedAt,
                          ActiveUpgradeView activeUpgrade, String gatewayKey, String gatewayName) {
            this(deviceKey, name, productKey, status, online, lastReportAt, createdAt, permissions, secretUpdatedAt,
                    activeRotation, firmwareVersion, firmwareChangedAt, activeUpgrade, gatewayKey, gatewayName,
                    (String) null);
        }

        /** V0.4-D 之前的构造（不带网关信息）。 */
        public DeviceView(String deviceKey, String name, String productKey, String status, boolean online,
                          Long lastReportAt, OffsetDateTime createdAt, java.util.Set<String> permissions,
                          OffsetDateTime secretUpdatedAt, ActiveRotationView activeRotation,
                          String firmwareVersion, OffsetDateTime firmwareChangedAt, ActiveUpgradeView activeUpgrade) {
            this(deviceKey, name, productKey, status, online, lastReportAt, createdAt, permissions, secretUpdatedAt,
                    activeRotation, firmwareVersion, firmwareChangedAt, activeUpgrade, null, null, (String) null);
        }

        public DeviceView(String deviceKey,String name,String productKey,String status,boolean online,Long lastReportAt,OffsetDateTime createdAt) {
            this(deviceKey,name,productKey,status,online,lastReportAt,createdAt,null);
        }

        /** V0.4-B 之前的构造（不带密钥生效时刻与进行中轮换）。 */
        public DeviceView(String deviceKey, String name, String productKey, String status, boolean online,
                          Long lastReportAt, OffsetDateTime createdAt, java.util.Set<String> permissions) {
            this(deviceKey, name, productKey, status, online, lastReportAt, createdAt, permissions, null, null);
        }

        /** V0.4-C 之前的构造（不带固件版本与进行中升级）。 */
        public DeviceView(String deviceKey, String name, String productKey, String status, boolean online,
                          Long lastReportAt, OffsetDateTime createdAt, java.util.Set<String> permissions,
                          OffsetDateTime secretUpdatedAt, ActiveRotationView activeRotation) {
            this(deviceKey, name, productKey, status, online, lastReportAt, createdAt, permissions, secretUpdatedAt,
                    activeRotation, null, null, null);
        }
    }

    /**
     * 创建设备的响应；deviceSecret 为明文密钥，仅此一次返回，之后无法再查看。
     */
    public record DeviceCreated(DeviceView device, String deviceSecret) {
    }

    /**
     * 重置密钥的响应；deviceSecret 为新的明文密钥，仅此一次返回。
     */
    public record SecretView(String deviceKey, String deviceSecret) {
    }

    /** 调整设备组织归属。 */
    public record AssignDeviceRequest(@NotBlank String siteCode, String assetCode) {
    }

    /** 设备组织归属视图。 */
    public record DeviceAssignmentView(String deviceKey, String siteCode, String assetCode) {
    }

    /**
     * 批量调整设备归属（V0.6-A）。经 {@code BatchRequestReader} 严格读取（未知字段 400 UNKNOWN_FIELD）；
     * 取值校验在服务内进行（错误码 INVALID_REQUEST / TOO_MANY_DEVICES），不用 Bean Validation。
     *
     * @param deviceKeys 设备 Key，去重后 1～200 个
     * @param siteCode   目标站点，必填
     * @param assetCode  目标资产（须属于目标站点）；空 = 挂在站点、不挂资产
     */
    public record BatchAssignRequest(List<String> deviceKeys, String siteCode, String assetCode) {
    }

    /**
     * 批量调整归属的结果。
     *
     * @param changed   实际移动的设备数
     * @param unchanged 已在目标位置、未改动的设备数
     */
    public record BatchAssignResult(int changed, int unchanged) {
    }
}
