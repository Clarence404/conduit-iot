package dev.conduit.server.ota;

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
}
