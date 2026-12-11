package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.command.JsonNodeTypeHandler;
import lombok.Data;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 告警规则（表 alarm_rule，带 tenant_id，受租户拦截器过滤）：一个产品、一种类型，可限定到一个项目或站点（至多一个）。
 * {@code params} 的结构随类型而异，由应用校验；每次修改 {@code version} 加一，规则缓存据此判断配置是否变化。
 */
@Data
@TableName(value = "alarm_rule", autoResultMap = true)
public class AlarmRuleEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long productId;
    /** 范围：更新时总是写入（清除范围需要写 null）。 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long scopeProjectId;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Long scopeSiteId;
    private String name;
    /** 规则类型（阈值持续 / 离线超时 / 按日累计）。 */
    private String type;
    private String severity;
    private Boolean enabled;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode params;
    /** 规则另填的通知邮箱（text[]）。 */
    @TableField(typeHandler = StringListArrayTypeHandler.class)
    private List<String> extraEmails;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String description;
    private Long version;
    private String createdByName;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}
