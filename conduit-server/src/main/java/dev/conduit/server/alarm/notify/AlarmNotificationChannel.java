package dev.conduit.server.alarm.notify;

import java.util.List;

/**
 * 告警通知通道（V0.5-B spec 5.1）。首个实现为 SMTP（{@link SmtpAlarmChannel}）；Webhook、短信等以后实现同一接口即可接入。
 * 没有任何实现 Bean 时发件箱照写、发送器不认领，告警详情显示「邮件通道未配置」。
 *
 * <p>实现不得记录收件人地址列表与正文；失败抛运行时异常，由发送器按退避重试。
 */
public interface AlarmNotificationChannel {

    /** 通道标识，如 {@code email}。 */
    String key();

    /**
     * 发送一封通知。
     *
     * @param to      收件人（已去重，非空）
     * @param subject 主题
     * @param body    纯文本正文
     * @throws RuntimeException 投递失败（发送器记一次失败并退避重试）
     */
    void send(List<String> to, String subject, String body);
}
