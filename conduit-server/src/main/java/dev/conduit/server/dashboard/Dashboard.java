package dev.conduit.server.dashboard;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.command.JsonNodeTypeHandler;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 仪表盘（表 dashboard，V26，带 tenant_id，受租户拦截器过滤，V0.6-A spec 5.1）。
 * <p>{@code scopeProjectId} / {@code scopeSiteId} 是仪表盘的可见与管理范围，至多一个非空（两者都空 = 全租户，
 * 数据库 check 保证）；资产不能作为范围。{@code layout} 是经 {@link LayoutValidator} 校验并补齐缺省值的布局 JSON，
 * 原样存 jsonb；{@code version} 每次修改加一，供乐观并发校验。
 */
@Data
@TableName(value = "dashboard", autoResultMap = true)
public class Dashboard {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long scopeProjectId;
    private Long scopeSiteId;
    private String name;
    private String description;
    /** 布局 JSON（schema 1，见 spec 5.2）；读写经 Jackson 类型处理器，同 batch_job.target。 */
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode layout;
    private Integer version;
    private String createdByName;
    private String updatedByName;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
    /** 组件数：只由列表摘要查询 {@link DashboardMapper#selectSummaryPage} 在 SQL 中算出，不是表字段；其他查询为 null。 */
    @TableField(exist = false)
    private Integer widgetCount;
}
