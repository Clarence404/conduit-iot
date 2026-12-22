package dev.conduit.server.notification;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 报表邮件的 SMTP 通道（V0.6-C spec 10）：复用 {@code spring.mail.*} 与发件人 {@code conduit.notification.email.from}，
 * 只在配置了 {@code spring.mail.host} 时注册。
 * <p>{@link MimeMessageHelper} 多部分邮件：正文纯文本 UTF-8，附件 {@code text/csv; charset=UTF-8}（内容即下载的 CSV，含 BOM）。
 * 非 ASCII 附件文件名由 Jakarta Mail 按 RFC 2231 编码参数（{@code mail.mime.encodeparameters} 缺省开启）。
 * 每个收件人一封、同一次调用批量提交；部分失败整次按失败处理（同 {@code SmtpAlarmChannel}）。
 */
@Component
@ConditionalOnProperty(name = "spring.mail.host")
public class SmtpReportChannel implements ReportMailChannel {

    /** 附件的内容类型。 */
    static final String CSV = "text/csv; charset=UTF-8";

    private final JavaMailSender mail;
    private final String from;

    public SmtpReportChannel(JavaMailSender mail, @Value("${conduit.notification.email.from:}") String from) {
        this.mail = mail;
        this.from = from;
    }

    /**
     * 逐个收件人组装多部分邮件并一次提交。
     *
     * @throws IllegalStateException                     未配置发件人地址
     * @throws org.springframework.mail.MailException    组装或投递失败
     */
    @Override
    public void send(List<String> to, String subject, String body, String attachmentName, byte[] attachment) {
        if (from == null || from.isBlank()) {
            throw new IllegalStateException("Report mail sender address is not configured");
        }
        MimeMessage[] messages = new MimeMessage[to.size()];
        for (int i = 0; i < messages.length; i++) {
            MimeMessage m = mail.createMimeMessage();
            try {
                MimeMessageHelper h = new MimeMessageHelper(m, true, StandardCharsets.UTF_8.name());
                h.setFrom(from);
                h.setTo(to.get(i));
                h.setSubject(subject);
                h.setText(body, false);
                if (attachment != null) {
                    h.addAttachment(attachmentName, new ByteArrayResource(attachment), CSV);
                }
            } catch (MessagingException e) {
                throw new MailPreparationException("Report mail could not be prepared", e);
            }
            messages[i] = m;
        }
        mail.send(messages);
    }
}
