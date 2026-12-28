package dev.conduit.server.notification;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.env.Environment;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;

import java.util.Properties;

/**
 * 按 {@code conduit.notification.email.tls} 设置发信的加密方式，平台全部邮件（邀请、告警、报表）共用：
 * {@code none} 不加密（缺省，演示收件箱）；{@code starttls} 先明文连接再升级为加密，服务器不支持时拒绝发送；
 * {@code ssl} 直接加密连接（通常是 465 端口）。
 *
 * <p>用一个取值代替 {@code spring.mail.properties} 里的几个开关：部署时只填一项，并且不会出现「可以加密但没要求加密」，
 * 那样在被降级时口令会以明文发出。加密时都核对服务器证书与主机名。
 */
@Component
public class MailTlsPostProcessor implements BeanPostProcessor {

    private final Environment env;

    public MailTlsPostProcessor(Environment env) {
        this.env = env;
    }

    /** 只处理发信 Bean；取值不认识时启动失败，不静默按明文发送。 */
    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof JavaMailSenderImpl sender) {
            apply(sender.getJavaMailProperties(), env.getProperty("conduit.notification.email.tls", "none"));
        }
        return bean;
    }

    static void apply(Properties p, String mode) {
        switch (mode.isBlank() ? "none" : mode.trim()) {
            case "none" -> {
            }
            case "starttls" -> {
                p.setProperty("mail.smtp.starttls.enable", "true");
                p.setProperty("mail.smtp.starttls.required", "true");
                p.setProperty("mail.smtp.ssl.checkserveridentity", "true");
            }
            case "ssl" -> {
                p.setProperty("mail.smtp.ssl.enable", "true");
                p.setProperty("mail.smtp.ssl.checkserveridentity", "true");
            }
            default -> throw new IllegalStateException(
                    "conduit.notification.email.tls must be none, starttls or ssl but was '" + mode + "'");
        }
    }
}
