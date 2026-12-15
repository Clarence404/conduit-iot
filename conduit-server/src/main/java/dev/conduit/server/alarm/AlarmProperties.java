package dev.conduit.server.alarm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 告警与规则配置（前缀 conduit.alarm，V0.5-B spec 5、6）。时长任一项非正时启动失败。
 *
 * @param rulePoll          规则缓存轮询间隔（查租户规则最大版本，有变化即重载）
 * @param deviceCacheTtl    设备到项目 / 站点 / 时区映射的缓存过期时间
 * @param notifyPoll        通知发件箱发送线程的轮询间隔
 * @param mergeWindow       同一（规则，设备）通知合并窗口
 * @param reconcileInterval 告警与通知对账间隔
 * @param retention         已关闭告警与终态通知的保留时长
 */
@ConfigurationProperties("conduit.alarm")
public record AlarmProperties(@DefaultValue("5s") Duration rulePoll,
                              @DefaultValue("5m") Duration deviceCacheTtl,
                              @DefaultValue("2s") Duration notifyPoll,
                              @DefaultValue("10m") Duration mergeWindow,
                              @DefaultValue("60s") Duration reconcileInterval,
                              @DefaultValue("90d") Duration retention) {

    /** 任一时长非正则启动失败。 */
    public AlarmProperties {
        if (!positive(rulePoll) || !positive(deviceCacheTtl) || !positive(notifyPoll) || !positive(mergeWindow)
                || !positive(reconcileInterval) || !positive(retention)) {
            throw new IllegalArgumentException("conduit.alarm 的 rule-poll / device-cache-ttl / notify-poll / "
                    + "merge-window / reconcile-interval / retention 必须为正数");
        }
    }

    /** 缺省配置（与 application.yml 一致），供不经 Spring 装配的测试使用。 */
    public static AlarmProperties defaults() {
        return new AlarmProperties(Duration.ofSeconds(5), Duration.ofMinutes(5), Duration.ofSeconds(2),
                Duration.ofMinutes(10), Duration.ofSeconds(60), Duration.ofDays(90));
    }

    private static boolean positive(Duration d) {
        return d != null && !d.isNegative() && !d.isZero();
    }
}
