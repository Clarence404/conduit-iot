package dev.conduit.server.mqttauth;

import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.security.SecretHasher;
import dev.conduit.server.tenant.system.CredentialPromotionMapper;
import dev.conduit.server.tenant.system.CredentialPromotionMapper.LockedDevice;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link CredentialPromotion} 单元测试：锁内路径出现任何意外运行时异常都归为 UNAVAILABLE（不抛出），
 * 鉴权随之拒绝并计 wrong_secret，鉴权回调绝不会变成 500。
 */
class CredentialPromotionTest {

    private final SecretHasher hasher = new SecretHasher();
    private final CredentialPromotionMapper mapper = mock(CredentialPromotionMapper.class);
    private final CredentialPromotion promotion = new CredentialPromotion(mapper, hasher,
            mock(DeviceIdentityCache.class), new TransactionTemplate(mock(PlatformTransactionManager.class)),
            Clock.systemUTC());

    private DeviceIdentity rotating() {
        return new DeviceIdentity(9L, "d1", 1L, "ENABLED", hasher.verifier(hasher.hash("old", "00")), "00", "pk",
                "ACTIVE", hasher.verifier(hasher.hash("n3w", "11")), "11", "r-01");
    }

    @Test
    void unexpectedRuntimeExceptionIsUnavailable() {
        when(mapper.lockDevice(anyLong(), anyString())).thenThrow(new IllegalArgumentException("boom"));

        assertThat(promotion.promote(rotating(), "n3w")).isEqualTo(CredentialPromotion.Result.UNAVAILABLE);
    }

    @Test
    void brokenInvariantUnderLockIsUnavailable() {
        when(mapper.lockDevice(anyLong(), anyString())).thenReturn(new LockedDevice(9L, "ENABLED", "ACTIVE",
                hasher.hash("old", "00"), "00", hasher.hash("n3w", "11"), "11", "r-01"));
        when(mapper.completeRotation(anyLong(), anyLong(), anyString(), any())).thenReturn(1);
        when(mapper.promotePending(anyLong(), anyLong(), anyString(), any())).thenReturn(0);

        assertThat(promotion.promote(rotating(), "n3w")).isEqualTo(CredentialPromotion.Result.UNAVAILABLE);
    }

    @Test
    void authDeniesAsWrongSecretInsteadOfFailing() {
        when(mapper.lockDevice(anyLong(), anyString())).thenThrow(new NullPointerException());
        DeviceIdentityLookup lookup = mock(DeviceIdentityLookup.class);
        when(lookup.findForMqtt("d1")).thenReturn(Optional.of(rotating()));
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        MqttAuthService auth = new MqttAuthService(new MqttAuthProperties("tok", "transport", "tp"), lookup, hasher,
                promotion, reg);

        assertThat(auth.authenticate("d1", "d1", "n3w").allow()).isFalse();

        assertThat(reg.get("conduit.mqtt.auth").tag("result", "deny").tag("reason", "wrong_secret").counter().count())
                .isEqualTo(1);
    }
}
