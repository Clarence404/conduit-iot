package dev.conduit.common.command;

import dev.conduit.common.device.DeviceKeyRules;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * 「断开一批设备」与下行条目之间的转换（V0.8-D）。设备停用、退役、删除、重置密钥或租户停用后由 server 写出，
 * transport 据此调用 EMQX 的批量断开接口。deviceKey 只含字母、数字与 {@code _.-}，payload 用换行分隔，不需要 JSON。
 *
 * <p>条目借用 {@link DownlinkCommand} 的格式：与单台设备无关的字段填占位符 {@code -}。
 */
public final class DisconnectRequest {

    /** 每个条目最多携带的设备数。 */
    public static final int MAX_KEYS = 500;
    private static final String NONE = "-";

    private DisconnectRequest() {
    }

    /**
     * 把设备 Key 切成若干条目，每条最多 {@link #MAX_KEYS} 个；空集合返回空列表。
     *
     * @param requestId 本次请求的标识，用于日志；多个条目时追加序号
     * @param expiresAt 过期时刻（毫秒）：EMQX 管理接口不可用时 transport 重试到这时为止
     */
    public static List<DownlinkCommand> toCommands(String requestId, Collection<String> deviceKeys, long expiresAt) {
        List<String> keys = List.copyOf(deviceKeys);
        List<DownlinkCommand> commands = new ArrayList<>();
        for (int from = 0; from < keys.size(); from += MAX_KEYS) {
            List<String> chunk = keys.subList(from, Math.min(from + MAX_KEYS, keys.size()));
            commands.add(new DownlinkCommand(requestId + "-" + commands.size(), NONE, NONE, NONE,
                    String.join("\n", chunk), expiresAt, DownlinkCommand.Kind.DISCONNECT));
        }
        return commands;
    }

    /**
     * 取出条目里的设备 Key，去掉不合规则的：以 conduit 开头的是平台自己的连接，绝不能断开。
     */
    public static List<String> deviceKeys(DownlinkCommand command) {
        return Arrays.stream(command.payload().split("\n")).filter(DisconnectRequest::disconnectable).toList();
    }

    private static boolean disconnectable(String key) {
        return !key.isBlank() && !key.toLowerCase(java.util.Locale.ROOT).startsWith(DeviceKeyRules.RESERVED_PREFIX);
    }
}
