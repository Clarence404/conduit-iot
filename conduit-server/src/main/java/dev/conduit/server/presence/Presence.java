package dev.conduit.server.presence;

import dev.conduit.common.message.UplinkVia;

/**
 * 设备在线状态快照（存于 Redis，由 EMQX 上下线事件与设备上报数据共同维护，见 {@link PresenceStore}）。
 *
 * @param online   当前是否在线
 * @param since    乱序保护用的状态时间戳（毫秒）：事件产生的状态取 EMQX 事件时间（上线或下线时刻）；
 *                 由数据产生的状态（无记录时推断上线、离线后超过宽限期重新上线）取 transport 接收时间。
 *                 数据永远不会推进已在线记录的 since，所以它不是「最近上报时间」
 * @param clientIp 事件中携带的客户端 IP，未知（或仅由数据推断上线）为空串
 * @param via      在线来源：{@link PresenceStore#VIA_DIRECT}（设备自己连 MQTT）或 {@code gateway:{网关 deviceKey}}
 *                 （经网关）；旧记录没有该字段，读取时视为 direct。下线事件只撤销同来源的在线状态
 */
public record Presence(boolean online, long since, String clientIp, String via) {

    /** 来源缺省为直连，供不关心来源的调用方与旧测试使用。 */
    public Presence(boolean online, long since, String clientIp) {
        this(online, since, clientIp, PresenceStore.VIA_DIRECT);
    }

    /** 能否下发：在线，且不是用 HTTP、CoAP 上报的设备（它没有连接，平台找不到它）。 */
    public boolean reachable() {
        return online && !connectionless();
    }

    /** 是否用 HTTP 或 CoAP 上报，没有连接。 */
    public boolean connectionless() {
        return UplinkVia.isConnectionless(via);
    }
}
