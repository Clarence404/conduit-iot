package dev.conduit.server.mqttauth;

import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.security.SecretHasher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 鉴权结论按原因计数（EMQX 只知道放行/拒绝，原因只有 server 知道），以及 V0.4-B 的退役优先拒绝与待生效密钥提升分支。
 * 提升本身（锁库复核）由 {@link CredentialPromotion} 负责，此处以 mock 固定其结论。
 */
class MqttAuthServiceTest {

    private static final String SALT = "00";
    private static final String PENDING_SALT = "11";
    private final SecretHasher hasher = new SecretHasher();
    private final DeviceIdentityLookup lookup = mock(DeviceIdentityLookup.class);
    private final CredentialPromotion promotion = mock(CredentialPromotion.class);
    private final SimpleMeterRegistry reg = new SimpleMeterRegistry();
    private final MqttAuthService service = new MqttAuthService(
            new MqttAuthProperties("tok", "transport", "tp"), lookup, hasher, promotion, reg);

    private void device(String key, String status, String tenantStatus) {
        when(lookup.findForMqtt(key)).thenReturn(Optional.of(new DeviceIdentity(key, 1L, status,
                hasher.verifier(hasher.hash("s3cret", SALT)), SALT, "pk", tenantStatus)));
    }

    /** 当前密钥 s3cret、待生效密钥 n3w 的设备。 */
    private DeviceIdentity rotating(String key, String status) {
        DeviceIdentity identity = new DeviceIdentity(9L, key, 1L, status,
                hasher.verifier(hasher.hash("s3cret", SALT)), SALT, "pk", "ACTIVE",
                hasher.verifier(hasher.hash("n3w", PENDING_SALT)), PENDING_SALT, "r-01");
        when(lookup.findForMqtt(key)).thenReturn(Optional.of(identity));
        return identity;
    }

    private double count(String result, String reason) {
        return reg.get("conduit.mqtt.auth").tag("result", result).tag("reason", reason).counter().count();
    }

    @Test
    void 每种结论都计入对应原因() {
        device("d1", "ENABLED", "ACTIVE");
        device("d2", "DISABLED", "ACTIVE");
        device("d3", "ENABLED", "DISABLED");

        service.authenticate("d1", "d1", "s3cret");
        service.authenticate("conduit-transport", "transport", "tp");
        service.authenticate("d1", "d1", "wrong");
        service.authenticate("d1", "d1", "wrong");
        service.authenticate("d2", "d2", "s3cret");
        service.authenticate("d3", "d3", "s3cret");
        service.authenticate("nope", "nope", "x");
        service.authenticate("other", "d1", "s3cret");
        service.authenticate("x-transport", "transport", "tp");
        service.authenticate(null, "d1", "s3cret");

        assertThat(count("allow", "device")).isEqualTo(1);
        assertThat(count("allow", "transport")).isEqualTo(1);
        assertThat(count("deny", "wrong_secret")).isEqualTo(2);
        assertThat(count("deny", "device_disabled")).isEqualTo(1);
        assertThat(count("deny", "tenant_disabled")).isEqualTo(1);
        assertThat(count("deny", "unknown_device")).isEqualTo(1);
        assertThat(count("deny", "client_id_mismatch")).isEqualTo(1);
        assertThat(count("deny", "transport_rejected")).isEqualTo(1);
        assertThat(count("deny", "missing_credentials")).isEqualTo(1);
    }

    @Test
    void registersTwelveCounterSeries() {
        assertThat(reg.find("conduit.mqtt.auth").counters()).hasSize(12);
        assertThat(count("deny", "wrong_secret")).isZero();
        assertThat(count("deny", "device_retired")).isZero();
        assertThat(count("allow", "device_pending_secret")).isZero();
    }

    @Test
    void 内部监听器只许transport连接() {
        device("d1", "ENABLED", "ACTIVE");

        assertThat(service.authenticate("conduit-transport-3", "transport", "tp", true))
                .isEqualTo(new MqttAuthService.Decision(true, true));
        assertThat(service.authenticate("d1", "d1", "s3cret", true).allow()).isFalse();
        assertThat(service.authenticate("d1", "d1", "s3cret", false).allow()).isTrue();

        assertThat(count("allow", "transport")).isEqualTo(1);
        assertThat(count("deny", "device_on_internal_listener")).isEqualTo(1);
        assertThat(count("allow", "device")).isEqualTo(1);
    }

    @Test
    void retiredDeniedBeforeDisabled() {
        // 退役设备的状态不是 ENABLED，若先判停用会被记成 device_disabled；租户停用时也先报退役
        when(lookup.findForMqtt("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 1L, "RETIRED",
                hasher.verifier(hasher.hash("s3cret", SALT)), SALT, "pk", "DISABLED")));

        assertThat(service.authenticate("d1", "d1", "s3cret").allow()).isFalse();

        assertThat(count("deny", "device_retired")).isEqualTo(1);
        assertThat(count("deny", "device_disabled")).isZero();
        assertThat(count("deny", "tenant_disabled")).isZero();
    }

    @Test
    void currentSecretWinsWithoutPromotion() {
        rotating("d1", "ENABLED");

        assertThat(service.authenticate("d1", "d1", "s3cret")).isEqualTo(new MqttAuthService.Decision(true, false));

        assertThat(count("allow", "device")).isEqualTo(1);
        verify(promotion, never()).promote(any(), anyString());
    }

    @Test
    void pendingSecretPromotes() {
        DeviceIdentity identity = rotating("d1", "ENABLED");
        when(promotion.promote(identity, "n3w")).thenReturn(CredentialPromotion.Result.PROMOTED);

        assertThat(service.authenticate("d1", "d1", "n3w")).isEqualTo(new MqttAuthService.Decision(true, false));

        assertThat(count("allow", "device_pending_secret")).isEqualTo(1);
        assertThat(count("allow", "device")).isZero();
    }

    @Test
    void alreadyPromotedByAnotherConnectionIsAllowed() {
        DeviceIdentity identity = rotating("d1", "ENABLED");
        when(promotion.promote(identity, "n3w")).thenReturn(CredentialPromotion.Result.ALREADY_CURRENT);

        assertThat(service.authenticate("d1", "d1", "n3w").allow()).isTrue();

        assertThat(count("allow", "device_pending_secret")).isEqualTo(1);
    }

    @Test
    void promotionRejectedCountsWrongSecret() {
        DeviceIdentity identity = rotating("d1", "ENABLED");
        when(promotion.promote(identity, "n3w")).thenReturn(CredentialPromotion.Result.REJECTED);

        assertThat(service.authenticate("d1", "d1", "n3w").allow()).isFalse();

        assertThat(count("deny", "wrong_secret")).isEqualTo(1);
        assertThat(count("allow", "device_pending_secret")).isZero();
    }

    @Test
    void promotionUnavailableDenies() {
        DeviceIdentity identity = rotating("d1", "ENABLED");
        when(promotion.promote(identity, "n3w")).thenReturn(CredentialPromotion.Result.UNAVAILABLE);

        assertThat(service.authenticate("d1", "d1", "n3w").allow()).isFalse();

        assertThat(count("deny", "wrong_secret")).isEqualTo(1);
    }

    @Test
    void noPendingMeansWrongSecret() {
        device("d1", "ENABLED", "ACTIVE");

        assertThat(service.authenticate("d1", "d1", "n3w").allow()).isFalse();

        assertThat(count("deny", "wrong_secret")).isEqualTo(1);
        verify(promotion, never()).promote(any(), anyString());
    }

    @Test
    void wrongSecretWithPendingNeverReachesDatabase() {
        rotating("d1", "ENABLED");

        assertThat(service.authenticate("d1", "d1", "neither").allow()).isFalse();

        assertThat(count("deny", "wrong_secret")).isEqualTo(1);
        verify(promotion, never()).promote(any(), anyString());
    }

    @Test
    void disabledDeviceWithPendingIsNotPromoted() {
        rotating("d1", "DISABLED");

        assertThat(service.authenticate("d1", "d1", "n3w").allow()).isFalse();

        assertThat(count("deny", "device_disabled")).isEqualTo(1);
        verify(promotion, never()).promote(any(), anyString());
    }
}
