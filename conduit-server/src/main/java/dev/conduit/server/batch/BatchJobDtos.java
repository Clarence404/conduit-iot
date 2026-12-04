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

    /**
     * 圈选预览请求：产品 + 范围 + 任务类型。
     *
     * @param type 任务类型，缺省 SET_DESIRED；决定按哪个权限点统计设备（ROTATE_SECRET 只计有 device.secret.rotate 的设备，
     *             其余三种为 device.command）
     */
    public record PreviewRequest(String productKey, TargetRequest target, String type) {
    }

    /**
     * 创建请求。数值参数为 null 时取默认值：rate 10、maxInFlight 100、canarySize 0（不灰度）、failureThreshold 20、
     * deadlineHours 24。
     *
     * @param type    SET_DESIRED、INVOKE_SERVICE、ROTATE_SECRET 或 UPGRADE_FIRMWARE
     * @param payload SET_DESIRED 为 {@code {"desired":{属性:值}}}；INVOKE_SERVICE 为 {@code {"service":"…","params":{…}}}；
     *                ROTATE_SECRET 缺省或 {@code {}}；UPGRADE_FIRMWARE 为 {@code {"packageId":…,"timeoutMinutes":…}}
     *                （见 {@link UpgradePayload}）
     */
    public record CreateBatchJobRequest(String name, String type, String productKey, TargetRequest target,
                                        JsonNode payload, Integer rate, Integer maxInFlight, Integer canarySize,
                                        Integer failureThreshold, Integer deadlineHours) {
    }

    /**
     * UPGRADE_FIRMWARE 的载荷（V0.4-C spec 5），经 {@code BatchRequestReader} 严格读取（未知字段 400 UNKNOWN_FIELD）。
     *
     * @param packageId      固件包 id，须属于任务产品（否则 400 PACKAGE_NOT_FOUND）
     * @param timeoutMinutes 单台升级有效期（分钟），5～1440，缺省 60；实际有效期另以任务跟踪截止为上限
     */
    public record UpgradePayload(Long packageId, Integer timeoutMinutes) {
    }

    /**
     * 预览中的一台设备。
     *
     * @param online 当前是否在线；在线状态读取失败时为 null
     */
    public record DeviceBrief(String deviceKey, String name, Boolean online) {
    }

    /** 圈选预览结果：匹配台数（已按调用者对该任务类型目标权限点的范围过滤、只含启用设备）与按 device_key 排序的前 20 台。 */
    public record PreviewView(int count, List<DeviceBrief> sample) {
    }

    /** 各状态台数，之和等于 total。 */
    public record Counts(int total, int pending, int running, int succeeded, int failed, int skipped, int unknown) {
    }

    /**
     * 失败率阈值判断所用的样本（spec 5.2 第 6 步、6.3），执行器 {@code BatchJobRound.thresholdExceeded} 与任务视图共用
     * {@link #of}：只统计上次「继续」之后新结束的设备。
     *
     * @param finished 样本中的结束台数（成功 + 失败 + 结果未知，跳过不计）
     * @param failed   样本中的失败台数；失败率 = failed / finished
     */
    public record ThresholdSample(int finished, int failed) {

        /**
         * 按总量增量计算样本。记 S / F / U 为当前成功 / 失败 / 结果未知台数，S0 / F0 / U0 为上次继续时的基线（未继续过为 0）：
         * <ul>
         *   <li>{@code finished = max((S + F + U) − (S0 + F0 + U0), 0)}：继续之后新结束的台数。UNKNOWN 被迟到证据改写为
         *       SUCCEEDED / FAILED 只在三项之间挪动，总量不变，所以不算新样本——继续之后只发生改写时样本为 0，不会立刻又暂停；
         *       成功改写也不会虚增样本、稀释失败率；</li>
         *   <li>{@code failed = min(max(F − F0, 0), finished)}：继续之后失败数的增量，含继续之后才确定为失败的改写（真实失败不被掩盖），
         *       但不超过样本数，失败率不超过 100 %。</li>
         * </ul>
         * 跳过（SKIPPED）不计入任何一项。
         */
        public static ThresholdSample of(BatchJob job) {
            int now = nz(job.getSucceededCount()) + nz(job.getFailedCount()) + nz(job.getUnknownCount());
            int base = nz(job.getThresholdBaseSucceeded()) + nz(job.getThresholdBaseFailed())
                    + nz(job.getThresholdBaseUnknown());
            int finished = Math.max(now - base, 0);
            int failed = Math.min(Math.max(nz(job.getFailedCount()) - nz(job.getThresholdBaseFailed()), 0), finished);
            return new ThresholdSample(finished, failed);
        }

        private static int nz(Integer v) {
            return v == null ? 0 : v;
        }
    }

    /**
     * 任务视图。
     *
     * @param target      圈选条件快照（type 与对象 id / 编码 / 名称），仅展示
     * @param payload     规范化后的载荷
     * @param waitingOnline 灰度暂停时首批中「等上线」且未结束的台数（其余状态为 0）；这些设备在 running 中，不计入 pending
     * @param thresholdSample 阈值判断样本（上次继续之后），见 {@link ThresholdSample}
     * @param permissions enforce 授权模式下调用者对该任务范围持有的 batch.* 权限（界面据此显示控制按钮）；shadow 模式为 null
     * @param targetVersion UPGRADE_FIRMWARE 的目标固件版本（由包取）；包已删除或其他类型为 null
     */
    public record BatchJobView(long id, String name, String type, String productKey, String productName,
                               JsonNode target, JsonNode payload, int rate, int maxInFlight, int canarySize,
                               int failureThreshold, int minSamplesForThreshold, OffsetDateTime deadline,
                               OffsetDateTime trackingUntil, String state, String pauseReason, Counts counts,
                               String createdByName, boolean impersonated, String resumedByName,
                               OffsetDateTime resumedAt, OffsetDateTime createdAt, OffsetDateTime startedAt,
                               OffsetDateTime finishedAt, int waitingOnline, ThresholdSample thresholdSample,
                               Set<String> permissions, String targetVersion) {
    }

    /**
     * 设备执行记录视图。
     *
     * @param deviceName 设备名称；设备已删除时为 null
     * @param refId      指令 id（INVOKE_SERVICE）、影子版本（SET_DESIRED）、轮换 id（ROTATE_SECRET）或升级 id（UPGRADE_FIRMWARE）
     */
    public record BatchItemView(int seq, String deviceKey, String deviceName, boolean deviceDeleted, String state,
                                String reason, String detail, String refId, int attempts, boolean waitingOnline,
                                OffsetDateTime nextAttemptAt, OffsetDateTime startedAt, OffsetDateTime finishedAt) {
    }
}
