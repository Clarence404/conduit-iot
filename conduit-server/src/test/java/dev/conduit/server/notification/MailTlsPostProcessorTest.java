package dev.conduit.server.notification;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.mail.MailSenderAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/** 发信加密方式：三种取值落到实际的发信 Bean 上，写错时启动失败。 */
class MailTlsPostProcessorTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MailSenderAutoConfiguration.class))
            .withBean(MailTlsPostProcessor.class)
            .withPropertyValues("spring.mail.host=smtp.example", "spring.mail.properties.mail.smtp.timeout=5000");

    private void check(String mode, java.util.function.Consumer<Properties> assertion) {
        runner.withPropertyValues("conduit.notification.email.tls=" + mode).run(c -> {
            Properties p = c.getBean(JavaMailSenderImpl.class).getJavaMailProperties();
            assertThat(p).as("原有设置保留").containsEntry("mail.smtp.timeout", "5000");
            assertion.accept(p);
        });
    }

    @Test
    void plainByDefault() {
        for (String mode : new String[]{"", "none"}) {
            check(mode, p -> assertThat(p).doesNotContainKeys("mail.smtp.starttls.enable", "mail.smtp.ssl.enable"));
        }
    }

    @Test
    void starttlsIsRequiredNotOptional() {
        check("starttls", p -> assertThat(p).containsEntry("mail.smtp.starttls.enable", "true")
                .containsEntry("mail.smtp.starttls.required", "true")
                .containsEntry("mail.smtp.ssl.checkserveridentity", "true"));
    }

    @Test
    void sslConnectsEncrypted() {
        check("ssl", p -> assertThat(p).containsEntry("mail.smtp.ssl.enable", "true")
                .containsEntry("mail.smtp.ssl.checkserveridentity", "true"));
    }

    @Test
    void unknownModeFailsStartup() {
        runner.withPropertyValues("conduit.notification.email.tls=yes")
                .run(c -> assertThat(c).hasFailed());
    }
}
