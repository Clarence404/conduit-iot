package dev.conduit.server.batch;

import dev.conduit.server.command.DeviceCommand;
import dev.conduit.server.command.DeviceCommandMapper;
import dev.conduit.server.credential.CredentialRotation;
import dev.conduit.server.credential.CredentialRotationMapper;
import dev.conduit.server.ota.OtaUpgrade;
import dev.conduit.server.ota.OtaUpgradeMapper;
import dev.conduit.server.shadow.DeviceShadow;
import dev.conduit.server.shadow.DeviceShadowMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 批量任务的结果推进（V0.4-A3 spec 4.3、5.2 第 3 步）：按指令状态 / 影子确认 / 轮换与升级状态把已下发设备映射到终态，批量查询，每轮最多
 * {@code conduit.batch.result-batch} 台（按记录 id 游标分页、到头回绕，避免长期等上线的设备挡住其余设备）。
 * <p><b>INVOKE_SERVICE</b>（ref_id = 指令 id）：
 * <ul>
 *   <li>SUCCEEDED → SUCCEEDED；FAILED → FAILED(DEVICE_FAILED，说明为回执码与消息)；</li>
 *   <li>NOT_SENT / TIMED_OUT → UNKNOWN（原因取指令的 failure_reason，没有时取指令状态）。A1 中这两种是暂定终态：跟踪期内
 *       若指令被改写为 SUCCEEDED / FAILED，执行记录同步改写，计数随之调整；失败率阈值不因事后改写回溯；</li>
 *   <li>PENDING / SENT 不变；指令查不到（设备删除时级联删除）→ SKIPPED(DEVICE_DELETED)。</li>
 * </ul>
 * <p><b>SET_DESIRED</b>（ref_id = 写入后的影子版本 v）：{@code acked_version ≥ v} → SUCCEEDED；
 * 拒绝版本 ≥ v → FAILED(REJECTED，说明为设备的 code / message)；设备已删除 → SKIPPED(DEVICE_DELETED)；
 * 其余不变，跟踪期满由 {@link #closeTracking} 记 UNKNOWN(NOT_ACKED)。
 * <p><b>ROTATE_SECRET</b>（ref_id = 轮换 id，不可改写）：COMPLETED → SUCCEEDED；REJECTED → FAILED(REJECTED，说明为设备的 code / message)；
 * EXPIRED 且原因 NO_ACK → FAILED(NO_ACK)，其他 EXPIRED → UNKNOWN(EXPIRED)；CANCELLED / SUPERSEDED → UNKNOWN（原因取轮换原因，没有时取状态）；
 * PENDING / ACKED 不变；轮换查不到（设备删除时级联删除）→ SKIPPED(DEVICE_DELETED)；跟踪期满仍未定的收口为 UNKNOWN(NO_RESULT)。
 * <p><b>UPGRADE_FIRMWARE</b>（ref_id = 升级 id，V0.4-C spec 5）：SUCCEEDED → SUCCEEDED；FAILED → FAILED(DEVICE_FAILED，说明为设备的
 * code / message)；TIMED_OUT(NO_ACK) → FAILED(NO_ACK)（设备不支持协议，计入失败率，之后不改写）；其他 TIMED_OUT →
 * UNKNOWN(TIMED_OUT)，跟踪期内升级被目标版本的 inform 改写为 SUCCEEDED 时同步改写为 SUCCEEDED（只有这一种 UNKNOWN 可改写，
 * 见 {@link BatchJobType#rewritableUnknownReason()}）；CANCELLED → UNKNOWN（原因取升级原因，没有时 CANCELLED）；
 * NOTIFIED / IN_PROGRESS 不变；升级查不到（设备删除时级联删除）→ SKIPPED(DEVICE_DELETED)；跟踪期满仍未定的收口为 UNKNOWN(NO_RESULT)。
 * <p>每批改写在一个事务中完成：先经 {@link BatchJobMapper#guard} 锁定任务行（失去租约则整批回滚），再逐条带源状态条件改写设备记录，
 * 最后按实际改动行数一次性调整计数。
 */
@Component
public class BatchResultTracker {

    private static final Logger log = LoggerFactory.getLogger(BatchResultTracker.class);

    /** 原因码：指令回执为失败。 */
    public static final String REASON_DEVICE_FAILED = "DEVICE_FAILED";
    /** 原因码：设备拒绝期望值。 */
    public static final String REASON_REJECTED = "REJECTED";
    /** 原因码：INVOKE_SERVICE 跟踪期满仍无结果。 */
    public static final String REASON_NO_RESULT = "NO_RESULT";
    /** 原因码：ROTATE_SECRET 轮换过期（设备已确认但新密钥未用于重连，或其他过期原因）。 */
    public static final String REASON_EXPIRED = "EXPIRED";
    /** 原因码：ROTATE_SECRET 设备始终没有确认新密钥。 */
    public static final String REASON_NO_ACK = "NO_ACK";
    /** 原因码：UPGRADE_FIRMWARE 升级有效期内没有结果（升级 TIMED_OUT(NO_RESULT)），跟踪期内仍可被改写为成功。 */
    public static final String REASON_TIMED_OUT = BatchJobType.UPGRADE_REWRITABLE_REASON;
    /** 原因码：SET_DESIRED 跟踪期满仍未确认。 */
    public static final String REASON_NOT_ACKED = "NOT_ACKED";
    /** detail 列长度上限。 */
    static final int MAX_DETAIL = 256;
    /** reason 列长度上限。 */
    static final int MAX_REASON = 32;

    private final BatchJobMapper jobs;
    private final BatchJobItemMapper items;
    private final DeviceCommandMapper commands;
    private final DeviceShadowMapper shadows;
    private final CredentialRotationMapper rotations;
    private final OtaUpgradeMapper upgrades;
    private final TransactionTemplate tx;
    private final BatchProperties props;
    /** 每个任务的结果游标（记录 id），只是本进程内的分页位置，丢失无害（从头再扫一遍）。 */
    private final Map<Long, Long> cursors = new ConcurrentHashMap<>();

    public BatchResultTracker(BatchJobMapper jobs, BatchJobItemMapper items, DeviceCommandMapper commands,
                              DeviceShadowMapper shadows, CredentialRotationMapper rotations, OtaUpgradeMapper upgrades,
                              TransactionTemplate tx, BatchProperties props) {
        this.jobs = jobs;
        this.items = items;
        this.commands = commands;
        this.shadows = shadows;
        this.rotations = rotations;
        this.upgrades = upgrades;
        this.tx = tx;
        this.props = props;
    }

    /**
     * 一台设备记录的状态改写。
     *
     * @param itemId 记录 id
     * @param from   源状态（条件 UPDATE 的条件）
     * @param to     目标状态
     * @param reason 原因码，可空
     * @param detail 补充说明，可空
     */
    public record Transition(long itemId, BatchItemState from, BatchItemState to, String reason, String detail) {
    }

    /**
     * INVOKE_SERVICE 一台设备的结果映射（纯函数）。
     *
     * @param item    RUNNING 或可改写的 UNKNOWN 记录
     * @param command 该记录 ref_id 对应的指令；查不到为 null
     * @return 需要的改写；不需要改写为 empty
     */
    public static Optional<Transition> mapCommand(BatchJobItem item, DeviceCommand command) {
        BatchItemState from = item.getState();
        if (from != BatchItemState.RUNNING && from != BatchItemState.UNKNOWN) {
            return Optional.empty();
        }
        if (command == null) {
            // 指令随设备删除级联删除；已结束（UNKNOWN）的记录保持原样
            return from == BatchItemState.RUNNING
                    ? Optional.of(new Transition(item.getId(), from, BatchItemState.SKIPPED,
                    BatchJobItem.REASON_DEVICE_DELETED, null))
                    : Optional.empty();
        }
        String status = command.getStatus();
        if (DeviceCommand.SUCCEEDED.equals(status)) {
            return Optional.of(new Transition(item.getId(), from, BatchItemState.SUCCEEDED, null, null));
        }
        if (DeviceCommand.FAILED.equals(status)) {
            return Optional.of(new Transition(item.getId(), from, BatchItemState.FAILED, REASON_DEVICE_FAILED,
                    replyDetail(command.getReplyCode(), command.getReplyMessage())));
        }
        if ((DeviceCommand.NOT_SENT.equals(status) || DeviceCommand.TIMED_OUT.equals(status))
                && from == BatchItemState.RUNNING) {
            String reason = command.getFailureReason() == null ? status : command.getFailureReason();
            return Optional.of(new Transition(item.getId(), from, BatchItemState.UNKNOWN, truncate(reason, MAX_REASON),
                    status));
        }
        return Optional.empty();
    }

    /**
     * SET_DESIRED 一台设备的结果映射（纯函数）。
     *
     * @param item   RUNNING 记录，ref_id 为写入后的影子版本
     * @param shadow 该设备的影子；设备已删除或没有影子为 null
     * @return 需要的改写；不需要改写为 empty
     */
    public static Optional<Transition> mapShadow(BatchJobItem item, DeviceShadow shadow) {
        if (item.getState() != BatchItemState.RUNNING) {
            return Optional.empty();
        }
        if (item.getDeviceId() == null) {
            return Optional.of(new Transition(item.getId(), BatchItemState.RUNNING, BatchItemState.SKIPPED,
                    BatchJobItem.REASON_DEVICE_DELETED, null));
        }
        if (shadow == null) {
            return Optional.empty();
        }
        long v;
        try {
            v = Long.parseLong(item.getRefId());
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        if (shadow.getAckedVersion() != null && shadow.getAckedVersion() >= v) {
            return Optional.of(new Transition(item.getId(), BatchItemState.RUNNING, BatchItemState.SUCCEEDED, null, null));
        }
        if (shadow.getRejectedVersion() != null && shadow.getRejectedVersion() >= v) {
            return Optional.of(new Transition(item.getId(), BatchItemState.RUNNING, BatchItemState.FAILED, REASON_REJECTED,
                    replyDetail(shadow.getRejectCode(), shadow.getRejectMessage())));
        }
        return Optional.empty();
    }

    /**
     * ROTATE_SECRET 一台设备的结果映射（纯函数）。轮换结果不可事后改写，只处理 RUNNING 记录。
     *
     * @param item     RUNNING 记录，ref_id 为轮换 id
     * @param rotation 该记录 ref_id 对应的轮换；查不到为 null
     * @return 需要的改写；轮换仍在进行中（PENDING / ACKED）或记录不是 RUNNING 为 empty
     */
    public static Optional<Transition> mapRotation(BatchJobItem item, CredentialRotation rotation) {
        if (item.getState() != BatchItemState.RUNNING) {
            return Optional.empty();
        }
        BatchItemState from = BatchItemState.RUNNING;
        if (rotation == null) {
            return Optional.of(new Transition(item.getId(), from, BatchItemState.SKIPPED,
                    BatchJobItem.REASON_DEVICE_DELETED, null));
        }
        String state = rotation.getState();
        if (CredentialRotation.COMPLETED.equals(state)) {
            return Optional.of(new Transition(item.getId(), from, BatchItemState.SUCCEEDED, null, null));
        }
        if (CredentialRotation.REJECTED.equals(state)) {
            return Optional.of(new Transition(item.getId(), from, BatchItemState.FAILED, REASON_REJECTED,
                    replyDetail(rotation.getDeviceCode(), rotation.getDeviceMessage())));
        }
        if (CredentialRotation.EXPIRED.equals(state)) {
            if (CredentialRotation.REASON_NO_ACK.equals(rotation.getReason())) {
                return Optional.of(new Transition(item.getId(), from, BatchItemState.FAILED, REASON_NO_ACK, null));
            }
            return Optional.of(new Transition(item.getId(), from, BatchItemState.UNKNOWN, REASON_EXPIRED,
                    rotation.getReason()));
        }
        if (CredentialRotation.CANCELLED.equals(state) || CredentialRotation.SUPERSEDED.equals(state)) {
            String reason = rotation.getReason() == null ? state : rotation.getReason();
            return Optional.of(new Transition(item.getId(), from, BatchItemState.UNKNOWN, truncate(reason, MAX_REASON),
                    state));
        }
        return Optional.empty();
    }

    /**
     * UPGRADE_FIRMWARE 一台设备的结果映射（纯函数）。RUNNING 记录按升级状态映射；UNKNOWN(TIMED_OUT) 记录只在升级被改写为
     * SUCCEEDED 时改写；其他记录（含 FAILED(NO_ACK)）不变。
     *
     * @param item    RUNNING 或 UNKNOWN 记录，ref_id 为升级 id
     * @param upgrade 该记录 ref_id 对应的升级；查不到为 null
     * @return 需要的改写；不需要改写为 empty
     */
    public static Optional<Transition> mapUpgrade(BatchJobItem item, OtaUpgrade upgrade) {
        BatchItemState from = item.getState();
        if (from == BatchItemState.UNKNOWN) {
            // 只有「结果未知」可被之后的成功改写；来自取消的 UNKNOWN、升级已查不到的保持原样
            if (REASON_TIMED_OUT.equals(item.getReason()) && upgrade != null
                    && OtaUpgrade.SUCCEEDED.equals(upgrade.getState())) {
                return Optional.of(new Transition(item.getId(), from, BatchItemState.SUCCEEDED, null, null));
            }
            return Optional.empty();
        }
        if (from != BatchItemState.RUNNING) {
            return Optional.empty();
        }
        if (upgrade == null) {
            return Optional.of(new Transition(item.getId(), from, BatchItemState.SKIPPED,
                    BatchJobItem.REASON_DEVICE_DELETED, null));
        }
        String state = upgrade.getState();
        if (OtaUpgrade.SUCCEEDED.equals(state)) {
            return Optional.of(new Transition(item.getId(), from, BatchItemState.SUCCEEDED, null, null));
        }
        if (OtaUpgrade.FAILED.equals(state)) {
            return Optional.of(new Transition(item.getId(), from, BatchItemState.FAILED, REASON_DEVICE_FAILED,
                    replyDetail(upgrade.getDeviceCode(), upgrade.getDeviceMessage())));
        }
        if (OtaUpgrade.TIMED_OUT.equals(state)) {
            if (OtaUpgrade.REASON_NO_ACK.equals(upgrade.getReason())) {
                return Optional.of(new Transition(item.getId(), from, BatchItemState.FAILED, REASON_NO_ACK, null));
            }
            return Optional.of(new Transition(item.getId(), from, BatchItemState.UNKNOWN, REASON_TIMED_OUT,
                    upgrade.getReason()));
        }
        if (OtaUpgrade.CANCELLED.equals(state)) {
            String reason = upgrade.getReason() == null ? state : upgrade.getReason();
            return Optional.of(new Transition(item.getId(), from, BatchItemState.UNKNOWN, truncate(reason, MAX_REASON),
                    state));
        }
        return Optional.empty();
    }

    /**
     * 推进一个任务的一批结果。
     *
     * @param job   任务（当前租户上下文中读到的）
     * @param owner 本执行者
     * @param now   当前时刻
     * @return 本次实际改写的设备数
     * @throws BatchLeaseLostException 已失去租约（整批回滚）
     */
    public int advance(BatchJob job, String owner, Instant now) {
        boolean rewritable = job.getType().rewritesUnknown() && now.isBefore(job.getTrackingUntil().toInstant());
        long after = cursors.getOrDefault(job.getId(), 0L);
        int limit = props.resultBatch();
        List<BatchJobItem> tracked = items.selectTracked(job.getId(), after, rewritable,
                job.getType().rewritableUnknownReason(), limit);
        cursors.put(job.getId(), tracked.size() < limit ? 0L : tracked.getLast().getId());
        if (tracked.isEmpty()) {
            return 0;
        }
        List<Transition> changes = switch (job.getType()) {
            case INVOKE_SERVICE -> mapCommands(tracked);
            case SET_DESIRED -> mapShadows(tracked);
            case ROTATE_SECRET -> mapRotations(tracked);
            case UPGRADE_FIRMWARE -> mapUpgrades(tracked);
        };
        if (changes.isEmpty()) {
            return 0;
        }
        return apply(job.getId(), owner, now, changes);
    }

    /**
     * 跟踪期满收口：仍为 RUNNING 的设备一律记 UNKNOWN（INVOKE_SERVICE、ROTATE_SECRET、UPGRADE_FIRMWARE 为 NO_RESULT，
     * SET_DESIRED 为 NOT_ACKED）。
     */
    public int closeTracking(BatchJob job, String owner, Instant now) {
        String reason = switch (job.getType()) {
            case INVOKE_SERVICE, ROTATE_SECRET, UPGRADE_FIRMWARE -> REASON_NO_RESULT;
            case SET_DESIRED -> REASON_NOT_ACKED;
        };
        OffsetDateTime at = odt(now);
        Integer n = tx.execute(status -> {
            requireLease(job.getId(), owner, at);
            int closed = items.closeRunning(job.getId(), reason, at);
            if (closed > 0) {
                jobs.adjust(job.getId(), new BatchCounts().move(BatchItemState.RUNNING, BatchItemState.UNKNOWN, closed), at);
            }
            return closed;
        });
        cursors.remove(job.getId());
        return n == null ? 0 : n;
    }

    /** 不再持有该任务时清掉游标。 */
    public void forget(long jobId) {
        cursors.remove(jobId);
    }

    /**
     * 在一个事务中按改写列表逐条条件 UPDATE，并按实际改动一次性调整计数。
     *
     * @return 实际改写的设备数
     */
    int apply(long jobId, String owner, Instant now, List<Transition> changes) {
        OffsetDateTime at = odt(now);
        Integer n = tx.execute(status -> {
            requireLease(jobId, owner, at);
            BatchCounts delta = new BatchCounts();
            int changed = 0;
            for (Transition t : changes) {
                if (items.transition(t.itemId(), t.from().name(), t.to().name(), t.reason(),
                        truncate(t.detail(), MAX_DETAIL), at) == 1) {
                    delta.move(t.from(), t.to());
                    changed++;
                }
            }
            if (!delta.isEmpty()) {
                jobs.adjust(jobId, delta, at);
            }
            return changed;
        });
        int changed = n == null ? 0 : n;
        if (changed > 0) {
            log.debug("Batch job {} results advanced: {} item(s)", jobId, changed);
        }
        return changed;
    }

    private List<Transition> mapCommands(List<BatchJobItem> tracked) {
        List<String> ids = tracked.stream().map(BatchJobItem::getRefId).filter(Objects::nonNull).distinct().toList();
        Map<String, DeviceCommand> byId = ids.isEmpty() ? Map.of()
                : commands.selectBatchIds(ids).stream().collect(Collectors.toMap(DeviceCommand::getId, Function.identity(),
                (a, b) -> a));
        List<Transition> out = new ArrayList<>();
        for (BatchJobItem item : tracked) {
            mapCommand(item, byId.get(item.getRefId())).ifPresent(out::add);
        }
        return out;
    }

    private List<Transition> mapRotations(List<BatchJobItem> tracked) {
        List<String> ids = tracked.stream().map(BatchJobItem::getRefId).filter(Objects::nonNull).distinct().toList();
        Map<String, CredentialRotation> byId = ids.isEmpty() ? Map.of()
                : rotations.selectBatchIds(ids).stream().collect(Collectors.toMap(CredentialRotation::getId,
                Function.identity(), (a, b) -> a));
        List<Transition> out = new ArrayList<>();
        for (BatchJobItem item : tracked) {
            mapRotation(item, byId.get(item.getRefId())).ifPresent(out::add);
        }
        return out;
    }

    private List<Transition> mapUpgrades(List<BatchJobItem> tracked) {
        List<String> ids = tracked.stream().map(BatchJobItem::getRefId).filter(Objects::nonNull).distinct().toList();
        Map<String, OtaUpgrade> byId = ids.isEmpty() ? Map.of()
                : upgrades.selectBatchIds(ids).stream().collect(Collectors.toMap(OtaUpgrade::getId,
                Function.identity(), (a, b) -> a));
        List<Transition> out = new ArrayList<>();
        for (BatchJobItem item : tracked) {
            mapUpgrade(item, byId.get(item.getRefId())).ifPresent(out::add);
        }
        return out;
    }

    private List<Transition> mapShadows(List<BatchJobItem> tracked) {
        List<Long> ids = tracked.stream().map(BatchJobItem::getDeviceId).filter(Objects::nonNull).distinct().toList();
        Map<Long, DeviceShadow> byDevice = ids.isEmpty() ? Map.of()
                : shadows.selectBatchIds(ids).stream().collect(Collectors.toMap(DeviceShadow::getDeviceId,
                Function.identity(), (a, b) -> a));
        List<Transition> out = new ArrayList<>();
        for (BatchJobItem item : tracked) {
            mapShadow(item, item.getDeviceId() == null ? null : byDevice.get(item.getDeviceId())).ifPresent(out::add);
        }
        return out;
    }

    private void requireLease(long jobId, String owner, OffsetDateTime at) {
        if (jobs.guard(jobId, owner, at) != 1) {
            throw new BatchLeaseLostException(jobId);
        }
    }

    /** 回执 / 拒绝的说明「code=…: message」，截到 256 字符。 */
    static String replyDetail(Integer code, String message) {
        String text = "code=" + code + (message == null || message.isEmpty() ? "" : ": " + message);
        return truncate(text, MAX_DETAIL);
    }

    static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        int cut = max;
        if (Character.isHighSurrogate(s.charAt(cut - 1))) {
            cut--;
        }
        return s.substring(0, cut);
    }

    private static OffsetDateTime odt(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
