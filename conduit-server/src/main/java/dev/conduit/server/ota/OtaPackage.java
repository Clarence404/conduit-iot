package dev.conduit.server.ota;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 固件包（表 ota_package，带 tenant_id，受租户拦截器过滤）：某产品的一个固件版本的元数据。文件内容按 1 MiB 分块
 * 存在 ota_package_chunk（见 {@link OtaPackageStore}），本实体不含内容。同一产品内版本唯一；产品删除时随之删除。
 */
@Data
@TableName("ota_package")
public class OtaPackage {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long productId;
    /** 版本号，规则见 {@link OtaVersions#valid}。 */
    private String version;
    /** 上传文件名（去路径、控制字符替换为 _、≤ 128 字符）。 */
    private String fileName;
    /** 文件字节数（1 字节～{@code conduit.ota.max-package-bytes}）。 */
    private Long sizeBytes;
    /** 文件的 SHA-256，小写十六进制。 */
    private String sha256;
    /** 厂商签名（平台只保存、原样转发，不验证），可为 null。 */
    private String sign;
    /** 签名算法；有签名时必填。 */
    private String signAlg;
    private String description;
    /** 上传人快照（用户名）。 */
    private String createdByName;
    private OffsetDateTime createdAt;
}
