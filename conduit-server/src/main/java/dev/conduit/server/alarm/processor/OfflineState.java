package dev.conduit.server.alarm.processor;

import dev.conduit.server.presence.PresenceStore;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * 离线超时处理器的单个（设备，规则）状态（V0.5-B spec 3.3）。编码首字节为格式版本：当前为 3（34 字节 + 来源），
 * 仍能读格式 2（34 字节，没有来源，按 {@code direct}）与格式 1（26 字节，另缺 {@code lastPresenceTs}，按离线起点补齐）。
 *
 * @param tenantId       设备所属租户（定时器回调没有事件，按 spec 6.1 状态里另存）
 * @param ruleVersion    状态所依据的规则版本（定时器回调据此判断规则是否已变）
 * @param offlineSince   离线起点（下线事件 ts，EMQX 时钟毫秒），-1 表示在线（或尚未见过下线事件）
 * @param lastPresenceTs 已处理的最新一条上下线事件的 ts（EMQX 时钟），没有为 {@link Long#MIN_VALUE}；
 *                       上下线事件只与上下线事件比较先后，不与设备时间（属性）或平台接收时间比较
 * @param open           处理器认为告警开着（只是提示，开启与恢复以数据库为准）
 * @param via            设备当前的接入来源（V0.4-D）：{@code direct} 或 {@code gateway:{网关 deviceKey}}，
 *                       与在线状态的 via 同一取值；下线事件只在已离线或来源相同时生效（同 {@code presence-apply.lua}）
 */
public record OfflineState(long tenantId, long ruleVersion, long offlineSince, long lastPresenceTs, boolean open,
                           String via) {

    /** 当前编码格式版本。 */
    static final byte FORMAT = 3;
    private static final byte FORMAT_2 = 2;
    private static final byte FORMAT_1 = 1;
    private static final int LENGTH_2 = 1 + 8 * 4 + 1;
    private static final int LENGTH_1 = 1 + 8 * 3 + 1;
    /** 来源字符串编码后的上限（gateway: 前缀 + 最长 32 位的 deviceKey，留足余量）。 */
    private static final int MAX_VIA_BYTES = 255;

    public OfflineState {
        via = via == null ? PresenceStore.VIA_DIRECT : via;
    }

    /** 来源为 {@code direct} 的状态（V0.5-B 的构造方式）。 */
    public OfflineState(long tenantId, long ruleVersion, long offlineSince, long lastPresenceTs, boolean open) {
        this(tenantId, ruleVersion, offlineSince, lastPresenceTs, open, PresenceStore.VIA_DIRECT);
    }

    /** 在线的初始状态，来源为 {@code via}。 */
    static OfflineState online(long tenantId, long ruleVersion, String via) {
        return new OfflineState(tenantId, ruleVersion, -1, Long.MIN_VALUE, false, via);
    }

    /** 规则配置变化：保留离线起点、最新上下线事件时间、「告警开着」与来源，只更新所依据的规则版本。 */
    OfflineState configChanged(long newVersion) {
        return new OfflineState(tenantId, newVersion, offlineSince, lastPresenceTs, open, via);
    }

    /** 记下已处理的最新上下线事件时间。 */
    OfflineState withPresence(long ts) {
        return new OfflineState(tenantId, ruleVersion, offlineSince, Math.max(lastPresenceTs, ts), open, via);
    }

    /** 改为离线：离线起点 = {@code since}，来源取下线事件的来源。 */
    OfflineState offline(long since, String newVia) {
        return new OfflineState(tenantId, ruleVersion, since, lastPresenceTs, false, newVia);
    }

    /** 改为在线：清掉离线起点与「告警开着」，来源取上线证据（上线事件或数据）的来源。 */
    OfflineState onlineVia(String newVia) {
        return new OfflineState(tenantId, ruleVersion, -1, lastPresenceTs, false, newVia);
    }

    /** 只改来源（在线时收到上线事件、或已离线时又收到下线事件）。 */
    OfflineState withVia(String newVia) {
        return new OfflineState(tenantId, ruleVersion, offlineSince, lastPresenceTs, open, newVia);
    }

    /** 编码（格式 3）：版本、租户、规则版本、离线起点、最新上下线事件时间、开着标记、来源（1 字节长度 + UTF-8）。 */
    byte[] encode() {
        byte[] v = via.getBytes(StandardCharsets.UTF_8);
        if (v.length > MAX_VIA_BYTES) {
            throw new IllegalStateException("来源过长: " + v.length);
        }
        return ByteBuffer.allocate(LENGTH_2 + 1 + v.length).put(FORMAT).putLong(tenantId).putLong(ruleVersion)
                .putLong(offlineSince).putLong(lastPresenceTs).put((byte) (open ? 1 : 0))
                .put((byte) v.length).put(v).array();
    }

    /**
     * 解码格式 3、2、1。格式 2、1 没有来源，按 {@code direct}；格式 1 的最新上下线事件时间取离线起点
     * （在线时取 {@link Long#MIN_VALUE}，即不限制）。
     *
     * @throws IllegalArgumentException 格式版本未知或长度不符
     */
    static OfflineState decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("未知的离线状态格式");
        }
        byte format = bytes[0];
        if (format == FORMAT) {
            if (bytes.length < LENGTH_2 + 1 || bytes.length != LENGTH_2 + 1 + (bytes[LENGTH_2] & 0xff)) {
                throw new IllegalArgumentException("离线状态长度不符: " + bytes.length);
            }
        } else if (format == FORMAT_2 || format == FORMAT_1) {
            int expected = format == FORMAT_2 ? LENGTH_2 : LENGTH_1;
            if (bytes.length != expected) {
                throw new IllegalArgumentException("离线状态长度不符: " + bytes.length);
            }
        } else {
            throw new IllegalArgumentException("未知的离线状态格式");
        }
        ByteBuffer b = ByteBuffer.wrap(bytes, 1, bytes.length - 1);
        long tenantId = b.getLong();
        long ruleVersion = b.getLong();
        long offlineSince = b.getLong();
        long lastPresence = format == FORMAT_1 ? (offlineSince >= 0 ? offlineSince : Long.MIN_VALUE) : b.getLong();
        boolean open = b.get() == 1;
        String via = PresenceStore.VIA_DIRECT;
        if (format == FORMAT) {
            byte[] v = new byte[b.get() & 0xff];
            b.get(v);
            via = new String(v, StandardCharsets.UTF_8);
        }
        return new OfflineState(tenantId, ruleVersion, offlineSince, lastPresence, open, via);
    }
}
