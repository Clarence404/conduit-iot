package dev.conduit.server.report;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.command.JsonNodeTypeHandler;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 报表运行记录（表 report_run，V29，带 tenant_id，受租户拦截器过滤，V0.6-C spec 5.1）。
 * <p><b>有意不映射 {@code content} 列</b>（gzip 的 CSV，单份可达数十 MiB）：列表与详情不读它，
 * 只有下载与发送经 {@link ReportRunMapper#selectContent} 读取。
 */
@Data
@TableName(value = "report_run", autoResultMap = true)
public class ReportRun {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long scheduleId;
    /** 触发方式：SCHEDULED / MANUAL。 */
    private String trigger;
    private String triggeredByName;
    private OffsetDateTime periodStart;
    private OffsetDateTime periodEnd;
    private String periodLabel;
    /** 入队时的计划快照：名称、类型、参数、范围、时区、频率。 */
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode definition;
    private RunState state;
    private RunReason reason;
    private Integer attempts;
    /** 到期时刻，认领后兼作租约令牌。 */
    private OffsetDateTime nextAttemptAt;
    private String lastError;
    private Integer rowCount;
    /** 未压缩的 CSV 字节数。 */
    private Integer sizeBytes;
    private String summary;
    /** 生成时取的语言（负责人的界面语言，zh-CN / en）；尚未生成与升级前的运行为空（中文）。 */
    private String locale;
    private Integer recipientCount;
    private OffsetDateTime createdAt;
    private OffsetDateTime generatedAt;
    private OffsetDateTime sentAt;
}
