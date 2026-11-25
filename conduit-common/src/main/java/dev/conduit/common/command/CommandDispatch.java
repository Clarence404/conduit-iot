package dev.conduit.common.command;

import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * transport 把指令下发结果报回上行总线时使用的消息（类型 {@link MessageType#COMMAND_DISPATCH}）。
 * 结果放在 attributes：commandId、outcome、reason（可无）、at；payload 为空。
 */
public final class CommandDispatch {

    /** 下发结果：已发出 / 确定未发出 / 结果未知。 */
    public enum Outcome { SENT, NOT_SENT, UNKNOWN }

    /**
     * 解析后的下发结果。
     *
     * @param reason 可为 null
     */
    public record Parsed(String commandId, Outcome outcome, String reason, long at) {
    }

    private CommandDispatch() {
    }

    /** 构造下发结果消息；reason 为 null 时不写该属性。 */
    public static RawMessage toMessage(String productKey, String deviceKey, String commandId,
                                       Outcome outcome, String reason, long at) {
        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("commandId", commandId);
        attrs.put("outcome", outcome.name());
        if (reason != null) {
            attrs.put("reason", reason);
        }
        attrs.put("at", Long.toString(at));
        return new RawMessage(productKey, deviceKey, MessageType.COMMAND_DISPATCH, null, at, attrs);
    }

    /**
     * 解析下发结果消息。
     *
     * @throws IllegalArgumentException commandId / outcome / at 缺失，或 outcome、at 取值非法
     */
    public static Parsed parse(RawMessage m) {
        Map<String, String> a = m.attributes();
        String commandId = a.get("commandId");
        String outcome = a.get("outcome");
        String at = a.get("at");
        if (commandId == null || commandId.isEmpty() || outcome == null || at == null) {
            throw new IllegalArgumentException("下发结果缺少 commandId / outcome / at");
        }
        return new Parsed(commandId, Outcome.valueOf(outcome), a.get("reason"), Long.parseLong(at));
    }
}
