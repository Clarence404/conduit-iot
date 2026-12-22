package dev.conduit.server.report;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.alarm.StringListArrayTypeHandler;
import dev.conduit.server.command.JsonNodeTypeHandler;
import lombok.Data;

import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 报表计划（表 report_schedule，V29，带 tenant_id，受租户拦截器过滤，V0.6-C spec 5.1）。
 * <p>{@code scopeProjectId} / {@code scopeSiteId} 至多一个非空（都空 = 全租户）；{@code weekday} 只有周报填
 * （ISO，1 = 周一）；{@code sendTime} 为 {@code timezone} 下的本地时刻；启用时 {@code nextRunAt} 非空。
 * {@code ownerUserId} 是执行身份，用户删除时置空。
 */
@Data
@TableName(value = "report_schedule", autoResultMap = true)
public class ReportSchedule {

    /** 自动停用原因：负责人已停用。人工停用时 {@code disabledReason} 为空。 */
    public static final String DISABLED_OWNER_DISABLED = "OWNER_DISABLED";
    /** 自动停用原因：负责人已没有所需权限。 */
    public static final String DISABLED_OWNER_NO_ACCESS = "OWNER_NO_ACCESS";
    /** 自动停用原因：范围对象解析不到。 */
    public static final String DISABLED_SCOPE_NOT_FOUND = "SCOPE_NOT_FOUND";
    /** 自动停用原因：没有负责人。 */
    public static final String DISABLED_NO_OWNER = "NO_OWNER";
    /** 自动停用原因：频率 / 星期 / 时刻 / 时区无法解析（数据被直接改坏），入队时停用。 */
    public static final String DISABLED_INVALID_RULE = "INVALID_RULE";

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long scopeProjectId;
    private Long scopeSiteId;
    private String name;
    private String description;
    private ReportType type;
    /** 类型参数，结构随类型而异，由应用校验。 */
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode params;
    private ReportFrequency frequency;
    private Integer weekday;
    private LocalTime sendTime;
    private String timezone;
    /** 另填的收件邮箱（text[]）。 */
    @TableField(typeHandler = StringListArrayTypeHandler.class)
    private List<String> extraEmails;
    private Boolean enabled;
    private String disabledReason;
    private OffsetDateTime nextRunAt;
    private Long ownerUserId;
    private Boolean ownerImpersonated;
    private String ownerName;
    private Integer version;
    private String createdByName;
    private String updatedByName;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}
