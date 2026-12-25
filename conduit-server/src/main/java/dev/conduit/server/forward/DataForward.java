package dev.conduit.server.forward;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import dev.conduit.server.alarm.StringListArrayTypeHandler;
import lombok.Data;
import lombok.ToString;

import java.time.OffsetDateTime;
import java.util.List;

/** 一个数据转发（表 data_forward，V0.7-B 第二批）。凭据只有密文；{@code probeAt} 非空表示异常、正在试探。 */
@Data
@TableName(value = "data_forward", autoResultMap = true)
public class DataForward {
    /** 转发方式。 */
    public enum Type { HTTP, KAFKA, MQTT }

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String name;
    private Type type;
    /** 完整地址可能带令牌参数，不写日志。 */
    @ToString.Exclude
    private String url;
    /** KAFKA：逗号分隔的 主机:端口；MQTT：一个 主机:端口。 */
    private String servers;
    private String topic;
    private Boolean tls;
    /** KAFKA 的认证方式：PLAIN / SCRAM-SHA-256 / SCRAM-SHA-512。 */
    private String mechanism;
    private String username;
    @ToString.Exclude
    private String passwordEnc;
    @ToString.Exclude
    private String authorizationEnc;
    @ToString.Exclude
    private String secretEnc;
    @ToString.Exclude
    private String prevSecretEnc;
    private OffsetDateTime prevSecretUntil;
    /** 空 = 全部产品。 */
    private Long productId;
    /** 只转发这些测点；空 = 全部。 */
    @TableField(typeHandler = StringListArrayTypeHandler.class)
    private List<String> properties;
    private Long scopeProjectId;
    private Long scopeSiteId;
    private Boolean enabled;
    private Integer consecutiveFailures;
    private OffsetDateTime probeAt;
    private OffsetDateTime lastSuccessAt;
    private OffsetDateTime lastResultAt;
    private String lastError;
    private Integer lastHttpStatus;
    private OffsetDateTime lastTestAt;
    private Integer version;
    private String createdByName;
    private String updatedByName;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}
