package dev.conduit.server.alarm;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

/**
 * 告警邮件通道是否已配置（供告警详情显示「邮件通道未配置」）。首个通道是 SMTP，复用邀请邮件的配置：存在
 * {@link JavaMailSender} Bean（即设置了 {@code spring.mail.host}）即视为已配置。通知通道接口落地后由其实现取代。
 */
@Component
public class AlarmChannelStatus {

    private final ObjectProvider<JavaMailSender> mail;

    public AlarmChannelStatus(ObjectProvider<JavaMailSender> mail) {
        this.mail = mail;
    }

    /** 邮件通道是否已配置。 */
    public boolean configured() {
        return mail.getIfAvailable() != null;
    }
}
