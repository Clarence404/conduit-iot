package dev.conduit.server.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.CommandDispatch;
import dev.conduit.common.command.CommandDispatch.Outcome;
import dev.conduit.server.command.CommandReplyParser.Reply;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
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

/** 状态改写器：条件 UPDATE 的参数、竞争失败后重读一次、找不到记录返回 false。数据库由 mock 代替。 */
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
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), any(), any(), any(), any())).thenReturn(1);

        assertThat(updater.applyDispatch(7L, "d1",
                new CommandDispatch.Parsed("c-1", Outcome.SENT, null, EXPIRES - 10))).isTrue();

        verify(mapper).applyDispatch("c-1", 7L, "d1", "PENDING", "SENT", null, odt(EXPIRES - 10), null);
    }

    @Test
    void lateSentReportOnTimedOutKeepsFinishedAtAndRecordsSentAt() {
        DeviceCommand timedOut = row("TIMED_OUT");
        timedOut.setFailureReason("NO_DISPATCH_REPORT");
        timedOut.setFinishedAt(odt(EXPIRES + 30_000));
        when(mapper.selectOne(any())).thenReturn(timedOut);
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), any(), any(), any(), any())).thenReturn(1);

        updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.SENT, null, EXPIRES + 5));

        verify(mapper).applyDispatch("c-1", 7L, "d1", "TIMED_OUT", "TIMED_OUT", null, odt(EXPIRES + 5),
                odt(EXPIRES + 30_000));
    }

    @Test
    void notSentReportRecordsReasonAndFinishedAt() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"));
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), any(), any(), any(), any())).thenReturn(1);

        updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.NOT_SENT, "NO_SUBSCRIBER", 5L));

        verify(mapper).applyDispatch("c-1", 7L, "d1", "PENDING", "NOT_SENT", "NO_SUBSCRIBER", null,
                odt(NOW.toEpochMilli()));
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
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), any(), any(), any(), any())).thenReturn(0);

        assertThat(updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.SENT, null, 1L))).isTrue();

        verify(mapper, times(1)).applyDispatch(any(), anyLong(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void lostRaceTwiceIsTreatedAsHandled() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"));
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), any(), any(), any(), any())).thenReturn(0);

        assertThat(updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.SENT, null, 1L))).isTrue();

        verify(mapper, times(2)).applyDispatch(any(), anyLong(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void rowDeletedDuringRaceReturnsFalse() {
        when(mapper.selectOne(any())).thenReturn(row("PENDING"), (DeviceCommand) null);
        when(mapper.applyDispatch(any(), anyLong(), any(), any(), any(), any(), any(), any())).thenReturn(0);

        assertThat(updater.applyDispatch(7L, "d1", new CommandDispatch.Parsed("c-1", Outcome.SENT, null, 1L)))
                .isFalse();
    }
}
