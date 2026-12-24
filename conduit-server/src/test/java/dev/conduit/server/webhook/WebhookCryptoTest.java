package dev.conduit.server.webhook;

import dev.conduit.server.auth.JwtProperties;
import dev.conduit.server.webhook.WebhookCrypto.UnreadableException;
import dev.conduit.server.webhook.WebhookCrypto.Use;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 签名固定样本（与 Python 的 hmac 互通）、加解密、跨租户 / 跨用途 / 换主密钥解不开。 */
class WebhookCryptoTest {

    private static WebhookCrypto crypto(String jwt) {
        return new WebhookCrypto(new JwtProperties(jwt, Duration.ofMinutes(15), Duration.ofDays(7), false));
    }

    /** 期望值由 python3 -c 'hmac.new(b"whsec_test", "1798106065.{\"a\":\"告警\"}".encode(), "sha256").hexdigest()' 得出。 */
    @Test
    void signatureMatchesPython() {
        String expected = "d239840d8b840efab3d684655a277b5cd4e17c28b2d974ba4026049aee3077f7";
        assertThat(WebhookCrypto.signature("whsec_test", null, 1798106065L, "{\"a\":\"告警\"}")).isEqualTo("v1=" + expected);
        String both = WebhookCrypto.signature("whsec_new", "whsec_test", 1798106065L, "{\"a\":\"告警\"}");
        assertThat(both.split(",")).hasSize(2);
        assertThat(both).endsWith(",v1=" + expected);
    }

    @Test
    void roundTripAndBinding() throws Exception {
        WebhookCrypto c = crypto("a-secret-of-at-least-32-bytes-long!!");
        String secret = c.newSecret();
        assertThat(secret).startsWith("whsec_").hasSize(49).isNotEqualTo(c.newSecret());
        String sealed = c.encrypt(7, Use.SECRET, secret);
        assertThat(sealed).doesNotContain(secret).isNotEqualTo(c.encrypt(7, Use.SECRET, secret));
        assertThat(sealed.length()).isLessThanOrEqualTo(256);
        assertThat(c.decrypt(7, Use.SECRET, sealed)).isEqualTo(secret);
        assertThat(c.decrypt(7, Use.SECRET, null)).isNull();
        assertThatThrownBy(() -> c.decrypt(8, Use.SECRET, sealed)).isInstanceOf(UnreadableException.class);
        assertThatThrownBy(() -> c.decrypt(7, Use.AUTHORIZATION, sealed)).isInstanceOf(UnreadableException.class);
        assertThatThrownBy(() -> crypto("another-secret-of-at-least-32-bytes").decrypt(7, Use.SECRET, sealed))
                .isInstanceOf(UnreadableException.class);
        assertThatThrownBy(() -> c.decrypt(7, Use.SECRET, "not base64!")).isInstanceOf(UnreadableException.class);
    }
}
