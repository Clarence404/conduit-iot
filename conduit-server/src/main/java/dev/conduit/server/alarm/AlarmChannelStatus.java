package dev.conduit.server.alarm;

import dev.conduit.server.alarm.notify.AlarmNotificationChannel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * 告警通知通道是否已配置（供告警详情显示「邮件通道未配置」）：存在 {@link AlarmNotificationChannel} Bean 即视为已配置。
 * 首个通道是 SMTP（{@code SmtpAlarmChannel}，设置了 {@code spring.mail.host} 时注册）；没有通道时发件箱照写、发送器不认领。
 */
@Component
public class AlarmChannelStatus {

    private final ObjectProvider<AlarmNotificationChannel> channels;

    public AlarmChannelStatus(ObjectProvider<AlarmNotificationChannel> channels) {
        this.channels = channels;
    }

    /** 通知通道是否已配置。 */
    public boolean configured() {
        return channels.orderedStream().findAny().isPresent();
    }
}
