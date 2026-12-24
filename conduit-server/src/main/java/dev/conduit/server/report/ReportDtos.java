package dev.conduit.server.report;

import dev.conduit.server.web.StoredTextSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.dashboard.DashboardDtos.ScopeRequest;
import dev.conduit.server.dashboard.DashboardDtos.ScopeView;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 报表计划接口的请求与视图（V0.6-C spec 9.1、9.2）。请求体经 {@link ReportRequestReader} 严格读取：顶层与 {@code scope}
 * 内只允许这里声明的字段，{@code params} 按类型另行检查；未声明字段 400 {@code UNKNOWN_FIELD}。
 * <p>范围请求复用仪表盘的 {@link ScopeRequest}（{@code type, projectCode, siteCode}，前端 {@code OrgTreeSelect} 已按它组装），
 * 视图复用 {@link ScopeView}（{@code type, code, name}）。
 */
public final class ReportDtos {

    private ReportDtos() {
    }

    /**
     * 创建计划。
     *
     * @param params     类型参数，按 {@code type} 严格读取；缺省为 {@code {}}
     * @param scope      必填；全租户写 {@code {"type":"TENANT"}}
     * @param weekday    周报必填 1～7（ISO，1 = 周一），其他频率必须为 null
     * @param sendTime   {@code HH:mm}
     * @param timezone   IANA 地区名，缺省 Asia/Shanghai
     * @param recipients 本租户用户名，0～20 个
     * @param extraEmails 另填邮箱，0～10 个
     * @param enabled    缺省 true
     */
    public record CreateReportRequest(String name, String description, String type, JsonNode params, ScopeRequest scope,
                                      String frequency, Integer weekday, String sendTime, String timezone,
                                      List<String> recipients, List<String> extraEmails, Boolean enabled) {
    }

    /**
     * 修改计划（整体替换）：字段同创建，{@code scope} 与 {@code expectedVersion} 必填，{@code description} 省略即清除，
     * {@code type} 不可改（400 {@code INVALID_REQUEST}，{@code path = type}），{@code enabled} 省略即保持原状。
     */
    public record UpdateReportRequest(String name, String description, String type, JsonNode params, ScopeRequest scope,
                                      String frequency, Integer weekday, String sendTime, String timezone,
                                      List<String> recipients, List<String> extraEmails, Boolean enabled,
                                      Integer expectedVersion) {
    }

    /** 用户引用（收件人）。 */
    public record UserRef(String username, String displayName) {
    }

    /** 计划最近一次运行的摘要（列表与详情）。 */
    public record LastRun(long id, RunState state, RunReason reason, String periodLabel, OffsetDateTime createdAt) {
    }

    /**
     * 调用者对计划的操作能力。
     *
     * @param manage   可修改、删除、启停、立即运行（{@code report.manage} + 类型的数据权限）
     * @param download 可下载运行文件（{@code report.read} + 类型的数据权限）
     */
    public record Permissions(boolean manage, boolean download) {
    }

    /**
     * 计划视图（spec 9.1）。
     *
     * @param sendTime       {@code HH:mm}
     * @param disabledReason 自动停用的原因；人工停用与启用中为 null
     * @param nextRunAt      下次定时运行时刻；停用时为 null
     * @param lastRun        最近一次运行；没有为 null
     */
    public record ScheduleView(long id, String name, String description, ReportType type, JsonNode params,
                               ScopeView scope, ReportFrequency frequency, Integer weekday, String sendTime,
                               String timezone, List<UserRef> recipients, List<String> extraEmails, boolean enabled,
                               String disabledReason, OffsetDateTime nextRunAt, String ownerName, LastRun lastRun,
                               int version, String createdByName, String updatedByName, OffsetDateTime createdAt,
                               OffsetDateTime updatedAt, Permissions permissions) {
    }

    /**
     * 运行视图（spec 9.2），不含文件内容与摘要。
     *
     * @param trigger     SCHEDULED / MANUAL
     * @param canDownload 有可下载的文件且调用者有下载权限
     */
    public record RunView(long id, String trigger, String triggeredByName, OffsetDateTime periodStart,
                          OffsetDateTime periodEnd, String periodLabel, RunState state, RunReason reason, int attempts,
                          @JsonSerialize(using = StoredTextSerializer.class) String lastError, Integer rowCount, Integer sizeBytes, Integer recipientCount,
                          OffsetDateTime createdAt, OffsetDateTime generatedAt, OffsetDateTime sentAt,
                          boolean canDownload) {
    }

    /**
     * 运行记录分页。
     *
     * @param channelConfigured 邮件通道是否已配置；未配置时运行停在 READY（已生成待发送）
     */
    public record RunPage(List<RunView> items, long total, int page, int size, boolean channelConfigured) {
    }

    /** 收件人候选。 */
    public record RecipientCandidate(String username, String displayName, boolean hasEmail) {
    }
}
