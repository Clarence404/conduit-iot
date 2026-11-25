package dev.conduit.server.command;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.common.command.CommandDispatch;
import dev.conduit.server.command.CommandReplyParser.Reply;
import dev.conduit.server.command.CommandTransitions.Change;
import dev.conduit.server.command.CommandTransitions.Status;
import dev.conduit.server.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.function.Function;

/**
 * 流水线用的指令状态改写：读当前状态 → {@link CommandTransitions} 计算改写 → 带源状态条件的 UPDATE（乐观并发）。
 *
 * <p>租户：流水线线程没有请求租户，这里以身份缓存给出的可信 tenantId 经 {@link TenantContext#callAs} 访问受租户过滤的
 * {@link DeviceCommandMapper}，语句本身也显式匹配 tenant_id 与 device_key，设备无法改动别的设备或租户的指令。
 *
 * <p>并发：UPDATE 匹配 0 行（另一个写入者——清扫、另一个流水线消费者——先改了状态）时重读并按新状态重算，
 * 直到更新成功、规则判定不变或记录不存在；每输一轮都说明别的写入者推进了状态，因此不会无限循环。
 * 连续 {@value #MAX_ATTEMPTS} 轮都输时抛 {@link OptimisticLockingFailureException}（可恢复），由流水线原地退避重试，
 * 消息保持未 ACK——绝不在没写进去的情况下返回「已处理」，否则回执会被静默丢失。
 * 数据库异常同样原样抛出，按可恢复错误规则退避重试。
 * 日志只记指令 id、设备与状态，不记回执 data。
 */
@Component
public class CommandStatusUpdater {

    private static final Logger log = LoggerFactory.getLogger(CommandStatusUpdater.class);

    /** 「读 → 算 → 条件更新」最多的轮数（含首轮）；超出后抛可恢复异常交给流水线退避重试。 */
    static final int MAX_ATTEMPTS = 5;

    private final DeviceCommandMapper commands;
    private final Clock clock;

    public CommandStatusUpdater(DeviceCommandMapper commands, Clock clock) {
        this.commands = commands;
        this.clock = clock;
    }

    /**
     * 应用 transport 的发送报告（SENT / NOT_SENT / UNKNOWN）。SENT 报告推翻已判的 NOT_SENT 时记一行 WARN
     * （平台先前的「没发出」被已发出的证据推翻，用于排查）。
     *
     * @return 找到属于该租户、该设备的指令返回 true（无论是否改变了状态）；找不到返回 false（调用方进死信 UNKNOWN_COMMAND）
     * @throws OptimisticLockingFailureException 连续多轮竞争失败（可恢复，见类注释）
     */
    public boolean applyDispatch(long tenantId, String deviceKey, CommandDispatch.Parsed d) {
        return apply(tenantId, deviceKey, d.commandId(), "dispatch " + d.outcome(), row -> {
            Status current = Status.valueOf(row.getStatus());
            boolean sentAtRecorded = row.getSentAt() != null;
            Optional<Change> change = CommandTransitions.onDispatch(current, sentAtRecorded, d.outcome(),
                    d.reason(), d.at(), row.getExpiresAt().toInstant().toEpochMilli());
            if (change.isEmpty()) {
                return null;
            }
            Change c = change.get();
            OffsetDateTime sentAt = d.outcome() == CommandDispatch.Outcome.SENT ? at(d.at()) : null;
            int n = commands.applyDispatch(row.getId(), tenantId, deviceKey, current.name(), sentAtRecorded,
                    c.to().name(), c.failureReason(), sentAt, finishedAt(current, c.to(), row));
            if (n == 1 && c.overturnedNotSent()) {
                log.warn("Command dispatch report overturned NOT_SENT: id={} deviceKey={} previousReason={} now={}",
                        row.getId(), deviceKey, row.getFailureReason(), c.to());
            }
            return new Applied(current, c, n);
        });
    }

    /**
     * 应用设备回执：写入回执码、消息与原样的 data；超时或已判 NOT_SENT 之后的回执标 late_reply，
     * 推翻 NOT_SENT 时记一行 WARN（平台的判断被设备推翻，用于排查）。
     *
     * @return 找到属于该租户、该设备的指令返回 true；找不到返回 false（调用方进死信 UNKNOWN_COMMAND）
     * @throws OptimisticLockingFailureException 连续多轮竞争失败（可恢复，见类注释）
     */
    public boolean applyReply(long tenantId, String deviceKey, Reply r) {
        return apply(tenantId, deviceKey, r.id(), "reply code=" + r.code(), row -> {
            Status current = Status.valueOf(row.getStatus());
            Optional<Change> change = CommandTransitions.onReply(current, r.code());
            if (change.isEmpty()) {
                return null;
            }
            Change c = change.get();
            int n = commands.applyReply(row.getId(), tenantId, deviceKey, current.name(), c.to().name(), r.code(),
                    r.message(), r.data(), c.late(), now());
            if (n == 1 && c.overturnedNotSent()) {
                log.warn("Command reply overturned NOT_SENT: id={} deviceKey={} previousReason={} code={}",
                        row.getId(), deviceKey, row.getFailureReason(), r.code());
            }
            return new Applied(current, c, n);
        });
    }

    /** 一次条件 UPDATE 的结果：源状态、改写与更新行数。 */
    private record Applied(Status from, Change change, int rows) {
    }

    /**
     * 公共的「读 → 算 → 条件更新」循环。step 返回 null 表示规则判定不改变任何字段。
     *
     * @return 记录存在返回 true，不存在（或不属于该租户 / 设备）返回 false
     * @throws OptimisticLockingFailureException 连续 {@value #MAX_ATTEMPTS} 轮条件更新都匹配 0 行（可恢复，调用方退避重试）
     */
    private boolean apply(long tenantId, String deviceKey, String commandId, String what,
                          Function<DeviceCommand, Applied> step) {
        return TenantContext.callAs(tenantId, () -> {
            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                DeviceCommand row = commands.selectOne(new LambdaQueryWrapper<DeviceCommand>()
                        .eq(DeviceCommand::getId, commandId)
                        .eq(DeviceCommand::getTenantId, tenantId)
                        .eq(DeviceCommand::getDeviceKey, deviceKey));
                if (row == null) {
                    log.debug("Command not found for {}: id={} deviceKey={}", what, commandId, deviceKey);
                    return false;
                }
                Applied applied = step.apply(row);
                if (applied == null) {
                    log.debug("Command {} unchanged by {}: status={}", commandId, what, row.getStatus());
                    return true;
                }
                if (applied.rows() == 1) {
                    log.debug("Command {} {} -> {} by {} (late={})", commandId, applied.from(), applied.change().to(),
                            what, applied.change().late());
                    return true;
                }
                log.debug("Command {} changed concurrently while applying {} (attempt {})", commandId, what, attempt);
            }
            // 每轮都被别的写入者抢先：本次改写尚未生效，不能当作已处理，交给流水线退避后整体重来
            throw new OptimisticLockingFailureException("Command " + commandId + " kept changing while applying "
                    + what + " (" + MAX_ATTEMPTS + " attempts)");
        });
    }

    /**
     * 发送报告改写后的 finished_at：进入 SENT 时清空（尚无结论）；状态不变（TIMED_OUT 收到晚到的 SENT 报告）时保留原值；
     * 其他进入有结论的状态时取当前时间。
     */
    private OffsetDateTime finishedAt(Status from, Status to, DeviceCommand row) {
        if (!to.finished()) {
            return null;
        }
        if (from == to && row.getFinishedAt() != null) {
            return row.getFinishedAt();
        }
        return now();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static OffsetDateTime at(long epochMillis) {
        return OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC);
    }
}
