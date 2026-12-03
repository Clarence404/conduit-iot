package dev.conduit.server.batch;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

/**
 * 批量任务接口的请求与响应体（V0.4-A3 spec 6.1、6.2）。
 */
public final class BatchJobDtos {

    private BatchJobDtos() {
    }

    /**
     * 圈选范围。项目 / 站点 / 资产三者至多选一个（各自可用 id 或编码，二者只填一个），都不选 = 本租户该产品全部设备；
     * 或者 {@code fromJobId}（与前三者互斥）：以来源任务中指定状态的设备为目标（spec 6.4）。
     *
     * @param states 仅 {@code fromJobId} 时有效，只能取 FAILED / UNKNOWN，缺省为两者
     */
    public record TargetRequest(Long projectId, String projectCode, Long siteId, String siteCode,
                                Long assetId, String assetCode, Long fromJobId, List<String> states) {
    }

    /** 圈选预览请求：产品 + 范围。 */
    public record PreviewRequest(String productKey, TargetRequest target) {
    }

    /**
     * 创建请求。数值参数为 null 时取默认值：rate 10、maxInFlight 100、canarySize 0（不灰度）、failureThreshold 20、
     * deadlineHours 24。
     *
     * @param type    SET_DESIRED 或 INVOKE_SERVICE
     * @param payload SET_DESIRED 为 {@code {"desired":{属性:值}}}；INVOKE_SERVICE 为 {@code {"service":"…","params":{…}}}
     */
    public record CreateBatchJobRequest(String name, String type, String productKey, TargetRequest target,
                                        JsonNode payload, Integer rate, Integer maxInFlight, Integer canarySize,
                                        Integer failureThreshold, Integer deadlineHours) {
    }

    /**
     * 预览中的一台设备。
     *
     * @param online 当前是否在线；在线状态读取失败时为 null
     */
    public record DeviceBrief(String deviceKey, String name, Boolean online) {
    }

    /** 圈选预览结果：匹配台数（已按调用者的 device.command 范围过滤、只含启用设备）与按 device_key 排序的前 20 台。 */
    public record PreviewView(int count, List<DeviceBrief> sample) {
    }

    /** 各状态台数，之和等于 total。 */
    public record Counts(int total, int pending, int running, int succeeded, int failed, int skipped, int unknown) {
    }

    /**
     * 失败率阈值判断所用的样本，与执行器 {@code BatchJobRound.thresholdExceeded} 同一口径：只统计上次「继续」之后
     * 结束的设备（累计数减去基线，各项不小于 0）。
     *
     * @param finished 样本中的结束台数（成功 + 失败 + 结果未知，跳过不计）
     * @param failed   样本中的失败台数；失败率 = failed / finished
     */
    public record ThresholdSample(int finished, int failed) {
    }

    /**
     * 任务视图。
     *
     * @param target      圈选条件快照（type 与对象 id / 编码 / 名称），仅展示
     * @param payload     规范化后的载荷
     * @param waitingOnline 灰度暂停时首批中「等上线」且未结束的台数（其余状态为 0）；这些设备在 running 中，不计入 pending
     * @param thresholdSample 阈值判断样本（上次继续之后），见 {@link ThresholdSample}
     * @param permissions enforce 授权模式下调用者对该任务范围持有的 batch.* 权限（界面据此显示控制按钮）；shadow 模式为 null
     */
    public record BatchJobView(long id, String name, String type, String productKey, String productName,
                               JsonNode target, JsonNode payload, int rate, int maxInFlight, int canarySize,
                               int failureThreshold, int minSamplesForThreshold, OffsetDateTime deadline,
                               OffsetDateTime trackingUntil, String state, String pauseReason, Counts counts,
                               String createdByName, boolean impersonated, String resumedByName,
                               OffsetDateTime resumedAt, OffsetDateTime createdAt, OffsetDateTime startedAt,
                               OffsetDateTime finishedAt, int waitingOnline, ThresholdSample thresholdSample,
                               Set<String> permissions) {
    }

    /**
     * 设备执行记录视图。
     *
     * @param deviceName 设备名称；设备已删除时为 null
     * @param refId      指令 id（INVOKE_SERVICE）或影子版本（SET_DESIRED）
     */
    public record BatchItemView(int seq, String deviceKey, String deviceName, boolean deviceDeleted, String state,
                                String reason, String detail, String refId, int attempts, boolean waitingOnline,
                                OffsetDateTime nextAttemptAt, OffsetDateTime startedAt, OffsetDateTime finishedAt) {
    }
}
