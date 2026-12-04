package dev.conduit.server.batch;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.command.JsonNodeTypeHandler;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 批量任务（表 batch_job，带 tenant_id，受租户拦截器过滤）：一个产品、一种操作，对创建时快照的一组设备按速率执行。
 * 字段语义见 V0.4-A3 spec 4.1、9 与 V15 注释。
 * <p>计数（{@code pendingCount} … {@code unknownCount}）之和恒等于 {@code total}。计数一律以「相对增减」与设备记录的
 * 状态改写放在同一事务中维护，增减量取条件 UPDATE 实际改动的行数，不重新汇总：
 * 接口只负责创建（全部计入待执行）与「无存活执行者时取消」（待执行 → 跳过）；其余改写都由执行器负责。
 * <p>{@code scopeProjectId} / {@code scopeSiteId} 是任务的可见范围（资产取其所属站点及项目，全租户两者为空），
 * 列表、详情与控制操作据此做显式范围过滤（spec 6.5）。
 */
@Data
@TableName(value = "batch_job", autoResultMap = true)
public class BatchJob {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String name;
    private BatchJobType type;
    private Long productId;
    /** 产品标识快照（展示与按产品筛选）。 */
    private String productKey;
    /** 圈选条件快照：{@code type}（TENANT / PROJECT / SITE / ASSET / JOB）及对应对象的 id、编码、名称，来源任务与状态。仅用于展示。 */
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode target;
    private Long scopeProjectId;
    private Long scopeSiteId;
    /** SET_DESIRED 为 {@code {"desired":{…}}}，INVOKE_SERVICE 为 {@code {"service":"…","params":{…}}}，ROTATE_SECRET 为 {@code {}}；值已按物模型规范化。 */
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode payload;
    private Integer rate;
    private Integer maxInFlight;
    private Integer canarySize;
    private Integer failureThreshold;
    private Integer minSamplesForThreshold;
    private OffsetDateTime deadline;
    private OffsetDateTime trackingUntil;
    private BatchJobState state;
    private PauseReason pauseReason;
    private Integer total;
    private Integer pendingCount;
    private Integer runningCount;
    private Integer succeededCount;
    private Integer failedCount;
    private Integer skippedCount;
    private Integer unknownCount;
    /** 最近一次「继续」时的计数基线：失败率只统计此后结束的设备。 */
    private Integer thresholdBaseSucceeded;
    private Integer thresholdBaseFailed;
    private Integer thresholdBaseUnknown;
    /** 执行身份：创建人，或最后一次「继续」的人。 */
    private Long runAsUserId;
    /** 执行身份是否为代入租户的平台管理员。 */
    private Boolean impersonated;
    private Long createdBy;
    private String createdByName;
    private Long resumedBy;
    private String resumedByName;
    private OffsetDateTime resumedAt;
    private OffsetDateTime createdAt;
    private OffsetDateTime startedAt;
    private OffsetDateTime finishedAt;
    private OffsetDateTime updatedAt;
    /** 执行者租约：实例标识与到期时刻；为空或已过期表示没有存活执行者。 */
    private String leaseOwner;
    private OffsetDateTime leaseUntil;
}
