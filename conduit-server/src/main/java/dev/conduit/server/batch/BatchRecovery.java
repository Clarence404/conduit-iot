package dev.conduit.server.batch;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.command.DeviceCommand;
import dev.conduit.server.command.DeviceCommandMapper;
import dev.conduit.server.credential.CredentialRotation;
import dev.conduit.server.credential.CredentialRotationMapper;
import dev.conduit.server.ota.OtaUpgrade;
import dev.conduit.server.ota.OtaUpgradeMapper;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.shadow.DesiredEntry;
import dev.conduit.server.shadow.DeviceShadow;
import dev.conduit.server.shadow.ShadowStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 执行者宕机后的补回（V0.4-A3 spec 5.3）。设备认领（PENDING → RUNNING）与调用 A1 / A2、回写 ref_id 不在同一事务：
 * 认领后、回写前宕机，设备停在「RUNNING 且无 ref_id」。新执行者看到这样的记录且 {@code started_at} 早于
 * {@code conduit.batch.stale-claim}（默认 60 秒）前时：
 * <ul>
 *   <li>INVOKE_SERVICE：查该设备在 started_at 之后、由本任务发起的指令（{@code device_command.batch_job_id}），
 *       找到即补回 ref_id（之后按指令状态推进），找不到判为未下发、置回 PENDING；</li>
 *   <li>SET_DESIRED：查影子中本任务涉及的属性是否带本任务的 {@code batchJobId}，是则以这些条目的最大版本补回，否则置回 PENDING；</li>
 *   <li>ROTATE_SECRET：按 {@code device_credential_rotation.batch_job_id} + device_id + {@code created_at ≥ started_at} 取最近一条的轮换 id 补回，
 *       找不到置回 PENDING；</li>
 *   <li>UPGRADE_FIRMWARE：按 {@code device_ota_upgrade.batch_job_id} + device_id + {@code created_at ≥ started_at} 取最近一条的升级 id 补回，
 *       找不到置回 PENDING。</li>
 * </ul>
 * <p><b>不重复的保证来自租约栅栏，而不是经过的时间</b>：执行器调用 A1 / A2 时在 {@link BatchContext} 中带上自己的租约 owner，
 * A1 插入指令、A2 写期望值的事务先经 {@link BatchLeaseFence} 以「本 owner 且租约未过期」锁任务行，失败即回滚。
 * 因此旧执行者的写入要么在新持有者认领之前提交（认领要等任务行锁释放，补回一定能查到），要么因租约已不属于它而回滚。
 * 旧执行者无论停顿多久（GC、虚拟机暂停、数据库分区），醒来后的调用都不会再生效；stale-claim 只决定多久之后去查，
 * 不承担正确性（仍须大于 lease，见 {@link BatchProperties}）。
 * <p>判不出时宁可当作未执行再执行一次（例如本任务写入的属性之后又被他人覆盖）。
 * <p>同一实例内 ref_id 在调用返回后立即回写，正常情况下不会有超过 60 秒的无 ref_id 记录；
 * 调用抛出意外异常时执行器也把记录留给这里处理（见 {@link BatchJobRound}）。
 */
@Component
public class BatchRecovery {

    private static final Logger log = LoggerFactory.getLogger(BatchRecovery.class);

    private final BatchJobMapper jobs;
    private final BatchJobItemMapper items;
    private final DeviceCommandMapper commands;
    private final CredentialRotationMapper rotations;
    private final OtaUpgradeMapper upgrades;
    private final ShadowStore shadows;
    private final PresenceStore presence;
    private final TransactionTemplate tx;
    private final BatchProperties props;

    public BatchRecovery(BatchJobMapper jobs, BatchJobItemMapper items, DeviceCommandMapper commands,
                         CredentialRotationMapper rotations, OtaUpgradeMapper upgrades, ShadowStore shadows,
                         PresenceStore presence, TransactionTemplate tx, BatchProperties props) {
        this.jobs = jobs;
        this.items = items;
        this.commands = commands;
        this.rotations = rotations;
        this.upgrades = upgrades;
        this.shadows = shadows;
        this.presence = presence;
        this.tx = tx;
        this.props = props;
    }

    /**
     * 处理一个任务中疑似宕机遗留的设备记录（每轮最多 result-batch 台）。
     *
     * @return 处理的设备数（补回或置回 PENDING）
     * @throws BatchLeaseLostException 已失去租约
     */
    public int recover(BatchJob job, String owner, Instant now) {
        OffsetDateTime at = odt(now);
        List<BatchJobItem> stale = items.selectStale(job.getId(), odt(now.minus(props.staleClaim())), props.resultBatch());
        int recovered = 0;
        int redo = 0;
        for (BatchJobItem item : stale) {
            Optional<Ref> ref = switch (job.getType()) {
                case INVOKE_SERVICE -> findCommand(job, item);
                case SET_DESIRED -> findShadow(job, item);
                case ROTATE_SECRET -> findRotation(job, item);
                case UPGRADE_FIRMWARE -> findUpgrade(job, item);
            };
            Boolean done = tx.execute(status -> {
                if (jobs.guard(job.getId(), owner, at) != 1) {
                    throw new BatchLeaseLostException(job.getId());
                }
                if (ref.isPresent()) {
                    return items.setRef(item.getId(), ref.get().id(), ref.get().waitingOnline()) == 1;
                }
                if (items.backToPending(item.getId(), null, null) == 1) {
                    jobs.adjust(job.getId(), new BatchCounts().move(BatchItemState.RUNNING, BatchItemState.PENDING), at);
                    return false;
                }
                return null;
            });
            if (Boolean.TRUE.equals(done)) {
                recovered++;
            } else if (Boolean.FALSE.equals(done)) {
                redo++;
            }
        }
        if (recovered + redo > 0) {
            log.info("Batch job stale items recovered: id={} tenant={} refRecovered={} backToPending={}", job.getId(),
                    job.getTenantId(), recovered, redo);
        }
        return recovered + redo;
    }

    /** 补回的引用：指令 id、影子版本、轮换 id 或升级 id，以及是否「等上线」。 */
    record Ref(String id, boolean waitingOnline) {
    }

    /** INVOKE_SERVICE：本任务在 started_at 之后为该设备建的最近一条指令。 */
    private Optional<Ref> findCommand(BatchJob job, BatchJobItem item) {
        if (item.getDeviceId() == null || item.getStartedAt() == null) {
            return Optional.empty();
        }
        List<DeviceCommand> found = commands.selectList(new LambdaQueryWrapper<DeviceCommand>()
                .eq(DeviceCommand::getBatchJobId, job.getId())
                .eq(DeviceCommand::getDeviceId, item.getDeviceId())
                .ge(DeviceCommand::getCreatedAt, item.getStartedAt())
                .orderByDesc(DeviceCommand::getCreatedAt)
                .last("limit 1"));
        return found.isEmpty() ? Optional.empty() : Optional.of(new Ref(found.getFirst().getId(), false));
    }

    /** ROTATE_SECRET：本任务在 started_at 之后为该设备建的最近一条轮换。 */
    private Optional<Ref> findRotation(BatchJob job, BatchJobItem item) {
        if (item.getDeviceId() == null || item.getStartedAt() == null) {
            return Optional.empty();
        }
        List<CredentialRotation> found = rotations.selectList(new LambdaQueryWrapper<CredentialRotation>()
                .eq(CredentialRotation::getBatchJobId, job.getId())
                .eq(CredentialRotation::getDeviceId, item.getDeviceId())
                .ge(CredentialRotation::getCreatedAt, item.getStartedAt())
                .orderByDesc(CredentialRotation::getCreatedAt)
                .last("limit 1"));
        return found.isEmpty() ? Optional.empty() : Optional.of(new Ref(found.getFirst().getId(), false));
    }

    /** UPGRADE_FIRMWARE：本任务在 started_at 之后为该设备建的最近一条升级。 */
    private Optional<Ref> findUpgrade(BatchJob job, BatchJobItem item) {
        if (item.getDeviceId() == null || item.getStartedAt() == null) {
            return Optional.empty();
        }
        List<OtaUpgrade> found = upgrades.selectList(new LambdaQueryWrapper<OtaUpgrade>()
                .eq(OtaUpgrade::getBatchJobId, job.getId())
                .eq(OtaUpgrade::getDeviceId, item.getDeviceId())
                .ge(OtaUpgrade::getCreatedAt, item.getStartedAt())
                .orderByDesc(OtaUpgrade::getCreatedAt)
                .last("limit 1"));
        return found.isEmpty() ? Optional.empty() : Optional.of(new Ref(found.getFirst().getId(), false));
    }

    /** SET_DESIRED：影子中本任务涉及的属性里带本任务 batchJobId 的条目的最大版本。 */
    private Optional<Ref> findShadow(BatchJob job, BatchJobItem item) {
        if (item.getDeviceId() == null) {
            return Optional.empty();
        }
        Optional<DeviceShadow> shadow = shadows.find(item.getDeviceId());
        if (shadow.isEmpty() || shadow.get().getDesired() == null) {
            return Optional.empty();
        }
        OptionalLong version = stampedVersion(job, shadow.get().getDesired());
        if (version.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Ref(Long.toString(version.getAsLong()), !online(item.getDeviceKey())));
    }

    /**
     * 期望值文档中本任务涉及、且带本任务 batchJobId 的条目的最大版本（纯函数）。
     *
     * @return 没有这样的条目为 empty
     */
    static OptionalLong stampedVersion(BatchJob job, Map<String, DesiredEntry> desired) {
        JsonNode wanted = job.getPayload() == null ? null : job.getPayload().get("desired");
        if (wanted == null || !wanted.isObject()) {
            return OptionalLong.empty();
        }
        long max = -1;
        for (Iterator<String> it = wanted.fieldNames(); it.hasNext(); ) {
            DesiredEntry e = desired.get(it.next());
            if (e != null && e.batchJobId() != null && e.batchJobId() == job.getId().longValue()) {
                max = Math.max(max, e.version());
            }
        }
        return max < 0 ? OptionalLong.empty() : OptionalLong.of(max);
    }

    private boolean online(String deviceKey) {
        try {
            return presence.get(deviceKey).map(Presence::reachable).orElse(false);
        } catch (RuntimeException e) {
            log.debug("Presence unavailable for {}, treating as offline", deviceKey);
            return false;
        }
    }

    private static OffsetDateTime odt(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
