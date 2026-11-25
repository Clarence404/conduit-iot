package dev.conduit.common.command;

import dev.conduit.common.command.CommandDispatch.Outcome;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link CommandDispatch} 的构造与解析往返。 */
class CommandDispatchTest {

    @Test
    void sentRoundTrip() {
        RawMessage m = CommandDispatch.toMessage("pk", "dev", "c-1", Outcome.SENT, null, 123L);
        assertThat(m.type()).isEqualTo(MessageType.COMMAND_DISPATCH);
        assertThat(m.payload()).isEmpty();
        assertThat(m.attributes()).doesNotContainKey("reason");
        assertThat(CommandDispatch.parse(m))
                .isEqualTo(new CommandDispatch.Parsed("c-1", Outcome.SENT, null, 123L));
    }

    @Test
    void notSentAndUnknownCarryReason() {
        RawMessage a = CommandDispatch.toMessage("pk", "dev", "c-2", Outcome.NOT_SENT, "NO_SUBSCRIBER", 5L);
        assertThat(CommandDispatch.parse(a))
                .isEqualTo(new CommandDispatch.Parsed("c-2", Outcome.NOT_SENT, "NO_SUBSCRIBER", 5L));
        RawMessage b = CommandDispatch.toMessage("pk", "dev", "c-3", Outcome.UNKNOWN, "TAKEOVER_UNKNOWN", 6L);
        assertThat(CommandDispatch.parse(b))
                .isEqualTo(new CommandDispatch.Parsed("c-3", Outcome.UNKNOWN, "TAKEOVER_UNKNOWN", 6L));
    }

    @Test
    void invalidOutcomeOrMissingFieldsThrow() {
        RawMessage bogus = new RawMessage("pk", "dev", MessageType.COMMAND_DISPATCH, null, 1L,
                Map.of("commandId", "c-1", "outcome", "BOGUS", "at", "1"));
        assertThatThrownBy(() -> CommandDispatch.parse(bogus)).isInstanceOf(IllegalArgumentException.class);
        RawMessage noId = new RawMessage("pk", "dev", MessageType.COMMAND_DISPATCH, null, 1L,
                Map.of("outcome", "SENT", "at", "1"));
        assertThatThrownBy(() -> CommandDispatch.parse(noId)).isInstanceOf(IllegalArgumentException.class);
        RawMessage noAt = new RawMessage("pk", "dev", MessageType.COMMAND_DISPATCH, null, 1L,
                Map.of("commandId", "c-1", "outcome", "SENT"));
        assertThatThrownBy(() -> CommandDispatch.parse(noAt)).isInstanceOf(IllegalArgumentException.class);
    }
}
