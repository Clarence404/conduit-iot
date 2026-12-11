package dev.conduit.server.alarm;

/** 告警规则类型（V0.5-B spec 3）：阈值持续、离线超时、按日累计；各对应一个规则运行时处理器。 */
public enum RuleType {
    /** 阈值持续：属性满足比较条件并持续 N 分钟后开告警。 */
    THRESHOLD,
    /** 离线超时：设备下线超过 N 分钟开告警。 */
    OFFLINE,
    /** 按日累计：站点时区一天内的累计值超过上限或低于下限。 */
    DAILY
}
