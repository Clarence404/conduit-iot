package dev.conduit.server.overview;

import dev.conduit.server.alarm.AlarmDtos.AlarmView;

import java.util.List;

/** 首页「现在怎么样」与「和平时比怎么样」两个接口的响应对象。某一块没有权限或读不到时为 null，不用 0 代替。 */
public final class HomeDtos {

    private HomeDtos() {
    }

    /** 需要关注的原因：离线、从未上报、今天告警频繁。 */
    public enum Reason { OFFLINE, NEVER_REPORTED, FREQUENT_ALARMS }

    /** GET /api/v1/overview/status。 */
    public record StatusView(AlarmSummary alarms, List<AttentionDevice> attention, List<SiteStatus> sites) {
    }

    /**
     * 告警概况。
     *
     * @param critical 活跃的紧急告警数，major、minor 同理
     * @param mine     指派给我且未关闭的告警数
     * @param top      未关闭的告警，先按级别、再按开启时刻倒序，最多 5 条
     */
    public record AlarmSummary(long critical, long major, long minor, long mine, List<AlarmView> top) {
    }

    /**
     * 需要关注的设备。
     *
     * @param since 离线开始的时刻（毫秒），其他原因为 null
     * @param count 今天新增的告警数，其他原因为 null
     */
    public record AttentionDevice(String deviceKey, String name, String productName, Reason reason, Long since, Long count) {
    }

    /**
     * 站点状态。
     *
     * @param deviceCount  启用的设备数
     * @param onlineCount  在线数；在线状态读不到时为 null
     * @param activeAlarms 活跃告警数；没有告警查看权时为 null
     */
    public record SiteStatus(String siteCode, String name, int deviceCount, Integer onlineCount, Long activeAlarms) {
    }

    /** GET /api/v1/overview/activity。 */
    public record ActivityView(Uplink uplink, List<Point> alarms) {
    }

    /**
     * 上报条数。
     *
     * @param hours             近 24 小时，最后一个是当前小时
     * @param today             今天到现在的条数；今天有小时没统计到时只含统计到的，全都没有时为 null
     * @param todayDone         今天已经过完的小时合计，与 yesterdaySameTime 比较用；数据不全时两者都为 null
     * @param yesterdaySameTime 昨天同样几个小时的合计
     */
    public record Uplink(List<Point> hours, Long today, Long todayDone, Long yesterdaySameTime) {
    }

    /** 一个时间点（开始时刻，毫秒）的数量；null 表示没有统计。 */
    public record Point(long at, Long count) {
    }
}
