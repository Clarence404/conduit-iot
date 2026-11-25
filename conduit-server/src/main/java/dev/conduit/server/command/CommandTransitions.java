package dev.conduit.server.command;

import dev.conduit.common.command.CommandDispatch.Outcome;

import java.util.List;
import java.util.Optional;

/**
 * 指令状态改写规则（V0.4-A1 spec 5.3），纯函数，不访问数据库。
 *
 * <p>原则：只有确定证据才判 NOT_SENT（确定没执行），其余不确定一律 TIMED_OUT（结果未知）；之后到达的更确定的证据可以改写较早的状态。
 * 返回 {@link Optional#empty()} 表示「不改变任何字段」，用于终态、重复报告与重复回执，使流水线对至少一次投递幂等。
 * 调用方（{@link CommandStatusUpdater}）负责把 {@link Change} 写成带源状态条件的 UPDATE。
 */
public final class CommandTransitions {

    /** 指令状态，名称与 device_command.status 列的取值一致。 */
    public enum Status {
        PENDING, SENT, SUCCEEDED, FAILED, TIMED_OUT, NOT_SENT;

        /** 是否已有结论（填 finished_at）：SUCCEEDED / FAILED / NOT_SENT 为终态，TIMED_OUT 为暂定终态。 */
        public boolean finished() {
            return this != PENDING && this != SENT;
        }
    }

    /**
     * 一次状态改写。
     *
     * @param to                目标状态
     * @param failureReason     写入 failure_reason 的值（null 表示清空）
     * @param late              回执是否晚到（源为 TIMED_OUT 或 NOT_SENT），写 late_reply
     * @param overturnedNotSent 回执或 SENT 报告推翻了 NOT_SENT 的判断（调用方记 WARN，用于排查）
     */
    public record Change(Status to, String failureReason, boolean late, boolean overturnedNotSent) {
    }

    /**
     * 超时清扫的一条规则：from 状态且已到期的记录改为 TIMED_OUT（清扫只产生「结果未知」，从不产生 NOT_SENT）。
     *
     * @param from          源状态
     * @param failureReason 写入的 failure_reason（可为 null）
     * @param withGrace     到期判断是否再加上发送报告宽限期（PENDING 需要：发送报告与遥测同走上行流，积压时会晚到）
     */
    public record SweepRule(Status from, String failureReason, boolean withGrace) {
    }

    /** PENDING 过期加宽限期后仍未收到任何发送报告时的 TIMED_OUT 原因。 */
    public static final String NO_DISPATCH_REPORT = "NO_DISPATCH_REPORT";

    private static final List<SweepRule> SWEEP_RULES = List.of(
            new SweepRule(Status.SENT, null, false),
            new SweepRule(Status.PENDING, NO_DISPATCH_REPORT, true));

    private CommandTransitions() {
    }

    /**
     * transport 的发送报告。
     * <ul>
     *   <li>SENT：PENDING、NOT_SENT，或尚无 sent_at 的 TIMED_OUT → SENT；若发出时刻 {@code at > expiresAt}，直接记为 TIMED_OUT
     *       （调用方填 sent_at）。源为 NOT_SENT 时标 overturnedNotSent（调用方记 WARN）：「已发出」比「没发出」更确定——
     *       认领重发时无订阅者报的 NOT_SENT、或多个消费者乱序处理时先到的 NOT_SENT，都可能晚于一次真实的发出。</li>
     *   <li>NOT_SENT：PENDING，或尚无 sent_at 的 TIMED_OUT → NOT_SENT（带原因）；SENT 及之后不受影响。</li>
     *   <li>UNKNOWN：PENDING → TIMED_OUT（带原因，如 TAKEOVER_UNKNOWN）。</li>
     * </ul>
     * 已有 sent_at 的 TIMED_OUT（曾报告已发出、到期后被清扫）不受任何发送报告影响：设备可能已经执行，
     * NOT_SENT 报告不能把它判为「确定没执行」；重复的 SENT 报告也不把它拉回 SENT（避免与清扫来回翻转）。
     * 改为 SENT 或因晚到的 SENT 报告记为 TIMED_OUT 时，failure_reason 清空：已经收到发送报告，NO_DISPATCH_REPORT /
     * TAKEOVER_UNKNOWN 不再成立。其他状态一律不变。
     *
     * @param sentAtRecorded 记录是否已有 sent_at（曾收到 SENT 报告）
     * @param at             transport 报告的时刻（毫秒；SENT 时为发出时刻）
     * @param expiresAt      指令过期时刻（毫秒）
     */
    public static Optional<Change> onDispatch(Status current, boolean sentAtRecorded, Outcome outcome, String reason,
                                              long at, long expiresAt) {
        boolean undecided = current == Status.PENDING || (current == Status.TIMED_OUT && !sentAtRecorded);
        return switch (outcome) {
            case SENT -> undecided || current == Status.NOT_SENT
                    ? Optional.of(new Change(at > expiresAt ? Status.TIMED_OUT : Status.SENT, null, false,
                            current == Status.NOT_SENT))
                    : Optional.empty();
            case NOT_SENT -> undecided
                    ? Optional.of(new Change(Status.NOT_SENT, reason, false, false))
                    : Optional.empty();
            case UNKNOWN -> current == Status.PENDING
                    ? Optional.of(new Change(Status.TIMED_OUT, reason, false, false))
                    : Optional.empty();
        };
    }

    /**
     * 设备回执（任何时候到达）：PENDING / SENT / TIMED_OUT / NOT_SENT → SUCCEEDED（code = 0）或 FAILED（其他，含 -1 设备判定过期）。
     * 源为 TIMED_OUT 或 NOT_SENT 时标 late；源为 NOT_SENT 时另标 overturnedNotSent。failure_reason 清空（已有设备给出的结论）。
     * SUCCEEDED / FAILED 不变（重复回执）。
     */
    public static Optional<Change> onReply(Status current, int code) {
        if (current == Status.SUCCEEDED || current == Status.FAILED) {
            return Optional.empty();
        }
        Status to = code == 0 ? Status.SUCCEEDED : Status.FAILED;
        boolean late = current == Status.TIMED_OUT || current == Status.NOT_SENT;
        return Optional.of(new Change(to, null, late, current == Status.NOT_SENT));
    }

    /** 超时清扫规则：SENT 到期 → TIMED_OUT；PENDING 到期加宽限期 → TIMED_OUT（NO_DISPATCH_REPORT）。 */
    public static List<SweepRule> sweepRules() {
        return SWEEP_RULES;
    }
}
