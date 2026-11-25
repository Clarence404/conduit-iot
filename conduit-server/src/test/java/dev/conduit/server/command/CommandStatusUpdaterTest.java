package dev.conduit.server.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.CommandDispatch;
import dev.conduit.common.command.CommandDispatch.Outcome;
import dev.conduit.server.command.CommandReplyParser.Reply;
import dev.conduit.server.pipeline.Backoff;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.TransientDataAccessException;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 状态改写器：条件 UPDATE 的参数、竞争失败后重读重算（最多 5 轮，超出抛可恢复异常）、找不到记录返回 false。数据库由 mock 代替。 */
class CommandStatusUpdaterTest {

    private static final Instant NOW = Instant.parse("2026-11-25T08:00:00Z");
    private static final long EXPIRES = NOW.toEpochMilli() - 1_000;

    DeviceCommandMapper mapper = mock(DeviceCommandMapper.class);
    CommandStatusUpdater updater = new CommandStatusUpdater(mapper, Clock.fixed(NOW, ZoneOffset.UTC));

    private static OffsetDateTime odt(long millis) {
        return OffsetDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
    }

    private static DeviceCommand row(String status) {
        DeviceCommand c = new DeviceCommand();
        c.setId("c-1");
        c.setTenantId(7L);
        c.setDeviceKey("d1");
        c.setStatus(status);
        c.setExpiresAt(odt(EXPIRES));
        return c;
    }

    @Test
    void missingCommandReturnsFalse() {
        when(mapper.selectOne(any())).thenReturn(null);

        assertThat(updater.applyReply(7L, "d1", new Reply("c-x", 0, null, null))).isFalse();
        assertThat(updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-x", Outcome.SENT, null, 1L))).isFalse();
        verify(mapper, never()).applyReply(anyString(), anyLong(), anyString(), anyString(), anyString(), anyInt(),
                any(), any(), anyBoolean(), any());
    }

    @Test
    void sentReportSetsSentAtAndClearsFinishedAt() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"));
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any())).thenReturn(1);

        assertThat(updater.applyDispatch(7L, "d1",
                new CommandDispatch.Parsed("c-1", Outcome.SENT, null, EXPIRES - 10))).isTrue();

        verify(mapper).applyDispatch("c-1", 7L, "d1", "PENDING", false, "SENT", null, odt(EXPIRES - 10), null);
    }

    @Test
    void lateSentReportOnTimedOutKeepsFinishedAtAndRecordsSentAt() {
        DeviceCommand timedOut = row("TIMED_OUT");
        timedOut.setFailureReason("NO_DISPATCH_REPORT");
        timedOut.setFinishedAt(odt(EXPIRES + 30_000));
        when(mapper.selectOne(any())).thenReturn(timedOut);
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any())).thenReturn(1);

        updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.SENT, null, EXPIRES + 5));

        verify(mapper).applyDispatch("c-1", 7L, "d1", "TIMED_OUT", false, "TIMED_OUT", null, odt(EXPIRES + 5),
                odt(EXPIRES + 30_000));
    }

    @Test
    void notSentReportRecordsReasonAndFinishedAt() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"));
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any())).thenReturn(1);

        updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.NOT_SENT, "NO_SUBSCRIBER", 5L));

        verify(mapper).applyDispatch("c-1", 7L, "d1", "PENDING", false, "NOT_SENT", "NO_SUBSCRIBER", null,
                odt(NOW.toEpochMilli()));
    }

    @Test
    void sentReportOverturnsNotSentAndWarns() {
        DeviceCommand notSent = row("NOT_SENT");
        notSent.setFailureReason("NO_SUBSCRIBER");
        notSent.setFinishedAt(odt(EXPIRES - 500));
        when(mapper.selectOne(any())).thenReturn(notSent);
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any())).thenReturn(1);
        ListAppender<ILoggingEvent> logs = captureLogs();

        assertThat(updater.applyDispatch(7L, "d1",
                new CommandDispatch.Parsed("c-1", Outcome.SENT, null, EXPIRES - 600))).isTrue();

        // 进入 SENT：记录发出时刻、清空原因与 finished_at
        verify(mapper).applyDispatch("c-1", 7L, "d1", "NOT_SENT", false, "SENT", null, odt(EXPIRES - 600), null);
        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN)
                .singleElement()
                .satisfies(e -> assertThat(e.getFormattedMessage()).contains("overturned NOT_SENT")
                        .contains("NO_SUBSCRIBER"));
    }

    @Test
    void lateSentReportOverturnsNotSentToTimedOut() {
        DeviceCommand notSent = row("NOT_SENT");
        notSent.setFailureReason("EXPIRED_BEFORE_SEND");
        notSent.setFinishedAt(odt(EXPIRES + 10));
        when(mapper.selectOne(any())).thenReturn(notSent);
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any())).thenReturn(1);
        ListAppender<ILoggingEvent> logs = captureLogs();

        updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.SENT, null, EXPIRES + 5));

        verify(mapper).applyDispatch("c-1", 7L, "d1", "NOT_SENT", false, "TIMED_OUT", null, odt(EXPIRES + 5),
                odt(NOW.toEpochMilli()));
        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).hasSize(1);
    }

    @Test
    void sentReportOnPendingDoesNotWarn() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"));
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any())).thenReturn(1);
        ListAppender<ILoggingEvent> logs = captureLogs();

        updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.SENT, null, EXPIRES - 10));

        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.WARN).isEmpty();
    }

    private ListAppender<ILoggingEvent> captureLogs() {
        Logger logger = (Logger) LoggerFactory.getLogger(CommandStatusUpdater.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        appenders.add(appender);
        return appender;
    }

    private final java.util.List<ListAppender<ILoggingEvent>> appenders = new java.util.ArrayList<>();

    @AfterEach
    void detachAppenders() {
        Logger logger = (Logger) LoggerFactory.getLogger(CommandStatusUpdater.class);
        appenders.forEach(logger::detachAppender);
    }

    @Test
    void replyOverturningNotSentIsLateAndStoresDataAsIs() throws Exception {
        DeviceCommand notSent = row("NOT_SENT");
        notSent.setFailureReason("NO_SUBSCRIBER");
        when(mapper.selectOne(any())).thenReturn(notSent);
        when(mapper.applyReply(any(), anyLong(), any(), any(), any(), anyInt(), any(), any(), anyBoolean(), any()))
                .thenReturn(1);
        var data = new ObjectMapper().readTree("{\"valve\":\"closed\"}");

        assertThat(updater.applyReply(7L, "d1", new Reply("c-1", 0, "ok", data))).isTrue();

        verify(mapper).applyReply("c-1", 7L, "d1", "NOT_SENT", "SUCCEEDED", 0, "ok", data, true,
                odt(NOW.toEpochMilli()));
    }

    @Test
    void duplicateReplyChangesNothing() {
        when(mapper.selectOne(any())).thenReturn(row("SUCCEEDED"));

        assertThat(updater.applyReply(7L, "d1", new Reply("c-1", 1, null, null))).isTrue();

        verify(mapper, never()).applyReply(any(), anyLong(), any(), any(), any(), anyInt(), any(), any(), anyBoolean(),
                any());
    }

    @Test
    void lostRaceIsReReadAndReapplied() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"), row("SENT"));
        when(mapper.applyReply(any(), anyLong(), any(), any(), any(), anyInt(), any(), any(), anyBoolean(), any()))
                .thenReturn(0, 1);

        assertThat(updater.applyReply(7L, "d1", new Reply("c-1", 0, null, null))).isTrue();

        verify(mapper).applyReply("c-1", 7L, "d1", "PENDING", "SUCCEEDED", 0, null, null, false,
                odt(NOW.toEpochMilli()));
        verify(mapper).applyReply("c-1", 7L, "d1", "SENT", "SUCCEEDED", 0, null, null, false,
                odt(NOW.toEpochMilli()));
    }

    @Test
    void lostRaceToTerminalStateIsNoOp() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"), row("SUCCEEDED"));
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any())).thenReturn(0);

        assertThat(updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.SENT, null, 1L))).isTrue();

        verify(mapper, times(1)).applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any());
    }

    @Test
    void dispatchIsAppliedAfterSeveralLostRounds() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"));
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any()))
                .thenReturn(0, 0, 0, 0, 1);

        assertThat(updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.SENT, null, 1L))).isTrue();

        verify(mapper, times(5)).applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any());
    }

    @Test
    void replyIsAppliedAfterSeveralLostRounds() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"), row("SENT"), row("TIMED_OUT"), row("SENT"));
        when(mapper.applyReply(any(), anyLong(), any(), any(), any(), anyInt(), any(), any(), anyBoolean(), any()))
                .thenReturn(0, 0, 0, 1);

        assertThat(updater.applyReply(7L, "d1", new Reply("c-1", 0, null, null))).isTrue();

        verify(mapper, times(4)).applyReply(any(), anyLong(), any(), any(), any(), anyInt(), any(), any(),
                anyBoolean(), any());
    }

    @Test
    void replyThatKeepsLosingThrowsRecoverableInsteadOfBeingDropped() {
        when(mapper.selectOne(any())).thenReturn(row("SENT"));
        when(mapper.applyReply(any(), anyLong(), any(), any(), any(), anyInt(), any(), any(), anyBoolean(), any()))
                .thenReturn(0);

        assertThatThrownBy(() -> updater.applyReply(7L, "d1", new Reply("c-1", 0, null, null)))
                .isInstanceOf(TransientDataAccessException.class)
                .satisfies(e -> assertThat(Backoff.isRecoverable(e)).isTrue());

        verify(mapper, times(5)).applyReply(any(), anyLong(), any(), any(), any(), anyInt(), any(), any(),
                anyBoolean(), any());
    }

    @Test
    void dispatchThatKeepsLosingThrowsRecoverable() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"));
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any())).thenReturn(0);

        assertThatThrownBy(() -> updater.applyDispatch(7L, "d1",
                new CommandDispatch.Parsed("c-1", Outcome.SENT, null, 1L)))
                .isInstanceOf(TransientDataAccessException.class);

        verify(mapper, times(5)).applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any());
    }

    @Test
    void notSentReportLeavesTimedOutWithSentAtAlone() {
        DeviceCommand swept = row("TIMED_OUT");
        swept.setSentAt(odt(EXPIRES - 100));
        when(mapper.selectOne(any())).thenReturn(swept);

        assertThat(updater.applyDispatch(7L, "d1",
                new CommandDispatch.Parsed("c-1", Outcome.NOT_SENT, "NO_SUBSCRIBER", 1L))).isTrue();
        assertThat(updater.applyDispatch(7L, "d1",
                new CommandDispatch.Parsed("c-1", Outcome.SENT, null, EXPIRES - 50))).isTrue();

        verify(mapper, never()).applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any());
    }

    @Test
    void rowDeletedDuringRaceReturnsFalse() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"), (DeviceCommand) null);
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), anyBoolean(), any(), any(), any(), any())).thenReturn(0);

        assertThat(updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.SENT, null, 1L)))
                .isFalse();
    }
}
