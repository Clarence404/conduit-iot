package dev.conduit.server.notification;

import dev.conduit.server.web.Localized;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

/** 第一个通知通道实现：SMTP。其他投递方式实现同一接口即可接入。 */
@Component
@ConditionalOnProperty(name = "spring.mail.host")
public class SmtpInvitationChannel implements InvitationNotificationChannel {
    private final JavaMailSender mail;
    private final String from;

    public SmtpInvitationChannel(JavaMailSender mail,
                                 @Value("${conduit.notification.email.from:}") String from) {
        this.mail = mail;
        this.from = from;
    }

    @Override public String key() { return "email"; }

    @Override public void send(String address, String inviteUrl, Localized texts) {
        if (from.isBlank()) throw new IllegalStateException("Invitation sender address is not configured");
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(address);
        message.setSubject(texts.get("mail.invitation.subject"));
        message.setText(texts.get("mail.invitation.body", inviteUrl));
        mail.send(message);
    }
}
