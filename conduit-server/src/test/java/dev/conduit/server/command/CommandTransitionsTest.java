package dev.conduit.server.command;

import dev.conduit.common.command.CommandDispatch.Outcome;
import dev.conduit.server.command.CommandTransitions.Change;
import dev.conduit.server.command.CommandTransitions.Status;
import dev.conduit.server.command.CommandTransitions.SweepRule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** 指令状态改写规则（spec 5.3）：每条合法转换与每个「不变」分支。 */
class CommandTransitionsTest {

    private static final long EXPIRES = 10_000L;

    // ---------- 回执 ----------

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"PENDING", "SENT"})
    void replyBeforeTimeoutSucceedsOrFailsWithoutLateFlag(Status from) {
        assertThat(CommandTransitions.onReply(from, 0))
                .contains(new Change(Status.SUCCEEDED, null, false, false));
        assertThat(CommandTransitions.onReply(from, 3))
                .contains(new Change(Status.FAILED, null, false, false));
    }

    @Test
    void deviceExpiredCodeIsFailed() {
        assertThat(CommandTransitions.onReply(Status.SENT, -1))
                .contains(new Change(Status.FAILED, null, false, false));
    }

    @Test
    void replyAfterTimeoutIsLate() {
        assertThat(CommandTransitions.onReply(Status.TIMED_OUT, 0))
                .contains(new Change(Status.SUCCEEDED, null, true, false));
        assertThat(CommandTransitions.onReply(Status.TIMED_OUT, 1))
                .contains(new Change(Status.FAILED, null, true, false));
    }

    @Test
    void replyOverturnsNotSentAndIsLate() {
        assertThat(CommandTransitions.onReply(Status.NOT_SENT, 0))
                .contains(new Change(Status.SUCCEEDED, null, true, true));
        assertThat(CommandTransitions.onReply(Status.NOT_SENT, 2))
                .contains(new Change(Status.FAILED, null, true, true));
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"SUCCEEDED", "FAILED"})
    void repeatedReplyChangesNothing(Status from) {
        assertThat(CommandTransitions.onReply(from, 0)).isEmpty();
        assertThat(CommandTransitions.onReply(from, 5)).isEmpty();
    }

    // ---------- SENT 报告 ----------

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"PENDING", "TIMED_OUT"})
    void sentReportBeforeExpiryMovesToSent(Status from) {
        assertThat(CommandTransitions.onDispatch(from, false, Outcome.SENT, null, EXPIRES, EXPIRES))
                .contains(new Change(Status.SENT, null, false, false));
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"PENDING", "TIMED_OUT"})
    void sentReportAfterExpiryIsTimedOut(Status from) {
        assertThat(CommandTransitions.onDispatch(from, false, Outcome.SENT, null, EXPIRES + 1, EXPIRES))
                .contains(new Change(Status.TIMED_OUT, null, false, false));
    }

    @Test
    void sentReportOverturnsNotSent() {
        // NOT_SENT 报告（认领重发时无订阅者，或 4 个消费者乱序）先到，SENT 证据后到：已发出的证据优先
        assertThat(CommandTransitions.onDispatch(Status.NOT_SENT, false, Outcome.SENT, null, EXPIRES, EXPIRES))
                .contains(new Change(Status.SENT, null, false, true));
    }

    @Test
    void lateSentReportOverturnsNotSentToTimedOut() {
        assertThat(CommandTransitions.onDispatch(Status.NOT_SENT, false, Outcome.SENT, null, EXPIRES + 1, EXPIRES))
                .contains(new Change(Status.TIMED_OUT, null, false, true));
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"SENT", "SUCCEEDED", "FAILED"})
    void sentReportLeavesOtherStatesUnchanged(Status from) {
        assertThat(CommandTransitions.onDispatch(from, false, Outcome.SENT, null, 1L, EXPIRES)).isEmpty();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs = {1L, EXPIRES + 1})
    void sentReportOnTimedOutWithSentAtChangesNothing(long at) {
        // 曾报告过 SENT、后被清扫为 TIMED_OUT：重复的 SENT 报告不再拉回 SENT
        assertThat(CommandTransitions.onDispatch(Status.TIMED_OUT, true, Outcome.SENT, null, at, EXPIRES)).isEmpty();
    }

    // ---------- NOT_SENT 报告 ----------

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"PENDING", "TIMED_OUT"})
    void notSentReportMovesToNotSentWithReason(Status from) {
        assertThat(CommandTransitions.onDispatch(from, false, Outcome.NOT_SENT, "NO_SUBSCRIBER", 1L, EXPIRES))
                .contains(new Change(Status.NOT_SENT, "NO_SUBSCRIBER", false, false));
        assertThat(CommandTransitions.onDispatch(from, false, Outcome.NOT_SENT, "EXPIRED_BEFORE_SEND", EXPIRES + 5, EXPIRES))
                .contains(new Change(Status.NOT_SENT, "EXPIRED_BEFORE_SEND", false, false));
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"SENT", "SUCCEEDED", "FAILED", "NOT_SENT"})
    void notSentReportLeavesOtherStatesUnchanged(Status from) {
        assertThat(CommandTransitions.onDispatch(from, false, Outcome.NOT_SENT, "NO_SUBSCRIBER", 1L, EXPIRES)).isEmpty();
    }

    @Test
    void notSentReportOnTimedOutWithSentAtChangesNothing() {
        // 曾报告过 SENT 的指令可能已执行，保持「结果未知」
        assertThat(CommandTransitions.onDispatch(Status.TIMED_OUT, true, Outcome.NOT_SENT, "NO_SUBSCRIBER", 1L, EXPIRES))
                .isEmpty();
    }

    // ---------- UNKNOWN 报告 ----------

    @Test
    void unknownReportTimesOutPendingWithReason() {
        assertThat(CommandTransitions.onDispatch(Status.PENDING, false, Outcome.UNKNOWN, "TAKEOVER_UNKNOWN", 1L, EXPIRES))
                .contains(new Change(Status.TIMED_OUT, "TAKEOVER_UNKNOWN", false, false));
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"SENT", "SUCCEEDED", "FAILED", "NOT_SENT", "TIMED_OUT"})
    void unknownReportLeavesOtherStatesUnchanged(Status from) {
        assertThat(CommandTransitions.onDispatch(from, false, Outcome.UNKNOWN, "TAKEOVER_UNKNOWN", 1L, EXPIRES)).isEmpty();
    }

    // ---------- 重复 ----------

    @Test
    void repeatedSentReportChangesNothing() {
        Optional<Change> first = CommandTransitions.onDispatch(Status.PENDING, false, Outcome.SENT, null, 1L, EXPIRES);
        assertThat(first).isPresent();
        assertThat(CommandTransitions.onDispatch(first.get().to(), false, Outcome.SENT, null, 1L, EXPIRES)).isEmpty();
    }

    @Test
    void repeatedNotSentReportChangesNothing() {
        Optional<Change> first = CommandTransitions.onDispatch(Status.PENDING, false, Outcome.NOT_SENT, "NO_SUBSCRIBER", 1L,
                EXPIRES);
        assertThat(first).isPresent();
        assertThat(CommandTransitions.onDispatch(first.get().to(), false, Outcome.NOT_SENT, "NO_SUBSCRIBER", 1L, EXPIRES))
                .isEmpty();
    }

    // ---------- 清扫 ----------

    @Test
    void sweepOnlyProducesTimedOut() {
        assertThat(CommandTransitions.sweepRules()).containsExactly(
                new SweepRule(Status.SENT, null, false),
                new SweepRule(Status.PENDING, "NO_DISPATCH_REPORT", true));
    }

    @Test
    void finishedStatusesAreTheOutcomeStates() {
        assertThat(Status.SUCCEEDED.finished()).isTrue();
        assertThat(Status.FAILED.finished()).isTrue();
        assertThat(Status.NOT_SENT.finished()).isTrue();
        assertThat(Status.TIMED_OUT.finished()).isTrue();
        assertThat(Status.PENDING.finished()).isFalse();
        assertThat(Status.SENT.finished()).isFalse();
    }
}
