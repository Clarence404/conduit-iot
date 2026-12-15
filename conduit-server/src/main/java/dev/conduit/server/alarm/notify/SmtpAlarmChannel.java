package dev.conduit.server.alarm.notify;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 告警通知的 SMTP 通道：复用邀请邮件的 SMTP 配置（{@code spring.mail.*}）与发件人 {@code conduit.notification.email.from}，
 * 只在配置了 {@code spring.mail.host} 时注册。
 *
 * <p>每个收件人一封（同一次调用批量提交），收件人之间互不可见。部分收件人投递失败时整次调用按失败处理、之后整体重试，
 * 已收到的人可能再收一次（至少一次）。
 */
@Component
@ConditionalOnProperty(name = "spring.mail.host")
public class SmtpAlarmChannel implements AlarmNotificationChannel {

    private final JavaMailSender mail;
    private final String from;

    public SmtpAlarmChannel(JavaMailSender mail, @Value("${conduit.notification.email.from:}") String from) {
        this.mail = mail;
        this.from = from;
    }

    @Override
    public String key() {
        return "email";
    }

    /**
     * 逐个收件人组装纯文本邮件并一次提交。
     *
     * @throws IllegalStateException 未配置发件人地址
     * @throws org.springframework.mail.MailException SMTP 投递失败
     */
    @Override
    public void send(List<String> to, String subject, String body) {
        if (from == null || from.isBlank()) {
            throw new IllegalStateException("Alarm mail sender address is not configured");
        }
        SimpleMailMessage[] messages = to.stream().map(address -> {
            SimpleMailMessage m = new SimpleMailMessage();
            m.setFrom(from);
            m.setTo(address);
            m.setSubject(subject);
            m.setText(body);
            return m;
        }).toArray(SimpleMailMessage[]::new);
        mail.send(messages);
    }
}
