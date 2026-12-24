package dev.conduit.server.ota;

import dev.conduit.server.web.StoredTextSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import java.time.OffsetDateTime;

/**
 * OTA 接口的请求与响应对象集合。视图从不包含固件内容与升级令牌。
 */
public final class OtaDtos {

    private OtaDtos() {
    }

    /**
     * 上传固件包的表单字段（multipart，文件另传）。空白字段视为未填。
     *
     * @param version     版本号（必填），规则见 {@link OtaVersions#valid}
     * @param sha256      期望的 SHA-256（可选，64 位十六进制，不区分大小写）；与计算值不一致时 400 CHECKSUM_MISMATCH
     * @param sign        厂商签名（可选，≤ 1024 字符）
     * @param signAlg     签名算法（有 sign 时必填，≤ 32 字符）
     * @param description 说明（可选，≤ 256 字符）
     */
    public record UploadRequest(String version, String sha256, String sign, String signAlg, String description) {
    }

    /**
     * 保存暂存包的请求体（{@code POST /api/v1/products/{productKey}/firmware}，JSON）。其余字段规则同 {@link UploadRequest}。
     *
     * @param stagingId 选中文件时 {@code POST …/firmware/staging} 返回的暂存 id（必填）
     */
    public record CreateRequest(Long stagingId, String version, String sha256, String sign, String signAlg,
                                String description) {

        /** 元数据部分，与一次性上传共用校验。 */
        UploadRequest fields() {
            return new UploadRequest(version, sha256, sign, signAlg, description);
        }
    }

    /**
     * 暂存上传的响应：文件已写入，尚未保存为正式包。
     *
     * @param id       暂存 id（保存时作为 stagingId 提交）
     * @param fileName 上传文件名
     * @param size     字节数
     * @param sha256   SHA-256 小写十六进制
     */
    public record StagingView(long id, String fileName, long size, String sha256) {

        /** 由暂存包实体构建视图。 */
        public static StagingView of(OtaPackage p) {
            return new StagingView(p.getId(), p.getFileName(), p.getSizeBytes(), p.getSha256());
        }
    }

    /**
     * 固件包视图（上传响应与列表项）。
     *
     * @param id            包 id
     * @param version       版本号
     * @param fileName      上传文件名
     * @param size          字节数
     * @param sha256        SHA-256 小写十六进制
     * @param sign          厂商签名，可为 null
     * @param signAlg       签名算法，可为 null
     * @param description   说明，可为 null
     * @param createdByName 上传人
     * @param createdAt     上传时刻
     */
    public record PackageView(long id, String version, String fileName, long size, String sha256, String sign,
                              String signAlg, String description, String createdByName, OffsetDateTime createdAt) {

        /** 由固件包实体构建视图。 */
        public static PackageView of(OtaPackage p) {
            return new PackageView(p.getId(), p.getVersion(), p.getFileName(), p.getSizeBytes(), p.getSha256(),
                    p.getSign(), p.getSignAlg(), p.getDescription(), p.getCreatedByName(), p.getCreatedAt());
        }
    }

    /**
     * 发起单台升级的请求体（{@code POST /api/v1/devices/{deviceKey}/ota-upgrades}）。
     *
     * @param packageId      目标固件包 id（必填，须属于设备的产品）
     * @param timeoutMinutes 升级有效期（分钟，5～1440），缺省 60；过期后下载 404、清扫记为 TIMED_OUT(NO_RESULT)
     */
    public record IssueRequest(Long packageId, Integer timeoutMinutes) {
    }

    /**
     * 一次升级的视图（升级记录列表、发起与取消的响应）。从不包含令牌及其哈希。
     *
     * @param id            升级 id（{@code u-} + ULID）
     * @param fromVersion   发起时设备已上报的版本，未上报为 null
     * @param targetVersion 目标版本
     * @param packageId     目标固件包 id；包删除后为 null
     * @param state         NOTIFIED / IN_PROGRESS / SUCCEEDED / FAILED / TIMED_OUT / CANCELLED
     * @param step          最近一次进度的步骤，未收到进度为 null
     * @param percent       最近一次进度的百分比
     * @param reason        结束原因码（SUPERSEDED / RETIRED / DISABLED / DISPATCH_FAILED / NO_ACK / NO_RESULT），人工取消为 null
     * @param deviceCode    设备报失败时的 code
     * @param deviceMessage 设备报失败时的 message
     * @param lateResult    TIMED_OUT 之后被设备上报的目标版本改写为 SUCCEEDED
     * @param createdByName 发起人快照（批量为「用户名（批量 #id）」）
     * @param batchJobId    发起该升级的批量任务 id，单台发起为 null
     */
    public record UpgradeView(String id, String fromVersion, String targetVersion, Long packageId, String state,
                              String step, Integer percent, String reason, Integer deviceCode, String deviceMessage,
                              boolean lateResult,
                              @JsonSerialize(using = StoredTextSerializer.class) String createdByName, Long batchJobId, OffsetDateTime createdAt,
                              OffsetDateTime progressAt, OffsetDateTime finishedAt, OffsetDateTime expiresAt) {

        /** 由升级记录构建视图（不取令牌哈希）。 */
        public static UpgradeView of(OtaUpgrade u) {
            return new UpgradeView(u.getId(), u.getFromVersion(), u.getTargetVersion(), u.getPackageId(), u.getState(),
                    u.getStep(), u.getPercent(), u.getReason(), u.getDeviceCode(), u.getDeviceMessage(),
                    Boolean.TRUE.equals(u.getLateResult()), u.getCreatedByName(), u.getBatchJobId(), u.getCreatedAt(),
                    u.getProgressAt(), u.getFinishedAt(), u.getExpiresAt());
        }
    }

    /**
     * 设备视图中「进行中的升级」摘要（NOTIFIED / IN_PROGRESS），没有时设备视图中为 null。
     *
     * @param id            升级 id
     * @param targetVersion 目标版本
     * @param state         NOTIFIED 或 IN_PROGRESS
     * @param step          最近一次进度的步骤
     * @param percent       最近一次进度的百分比
     * @param expiresAt     有效期截止
     */
    public record ActiveUpgradeView(String id, String targetVersion, String state, String step, Integer percent,
                                    OffsetDateTime expiresAt) {
    }
}
