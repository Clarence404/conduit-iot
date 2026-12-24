package dev.conduit.server.webhook;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import dev.conduit.server.alarm.StringListArrayTypeHandler;
import lombok.Data;
import lombok.ToString;

import java.time.OffsetDateTime;
import java.util.List;

/** 一个事件推送（表 webhook，V0.7-B）。密钥与 Authorization 只有密文；{@code probeAt} 非空表示异常、正在试探。 */
@Data
@TableName(value = "webhook", autoResultMap = true)
public class Webhook {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String name;
    /** 完整地址可能带令牌参数，不写日志。 */
    @ToString.Exclude
    private String url;
    private Boolean onAlarm;
    private Boolean onHandling;
    private Boolean onPresence;
    /** 只推这些级别的告警；空 = 全部。 */
    @TableField(typeHandler = StringListArrayTypeHandler.class)
    private List<String> severities;
    private Long scopeProjectId;
    private Long scopeSiteId;
    private Boolean enabled;
    @ToString.Exclude
    private String secretEnc;
    @ToString.Exclude
    private String prevSecretEnc;
    private OffsetDateTime prevSecretUntil;
    @ToString.Exclude
    private String authorizationEnc;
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
