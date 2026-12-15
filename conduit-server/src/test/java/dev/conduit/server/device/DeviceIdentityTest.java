package dev.conduit.server.device;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DeviceIdentity 单元测试：租户状态与退役判断、待生效密钥判断，旧缓存 JSON（含哈希、没有校验值）能读出但校验值为 null
 * （由 DeviceIdentityCache 按未命中处理），新格式 JSON 不含任何哈希。
 */
class DeviceIdentityTest {

    @Test
    void tenantActiveFollowsTheTenantStatus() {
        assertThat(new DeviceIdentity("dk", 1, "ENABLED", "v", "s", "pk", "ACTIVE").tenantActive()).isTrue();
        assertThat(new DeviceIdentity("dk", 1, "ENABLED", "v", "s", "pk", "DISABLED").tenantActive()).isFalse();
        assertThat(new DeviceIdentity("dk", 1, "ENABLED", "v", "s", "pk", null).tenantActive()).isTrue();
    }

    @Test
    void sevenArgConstructorLeavesNewFieldsEmpty() {
        DeviceIdentity identity = new DeviceIdentity("dk", 1, "ENABLED", "v", "s", "pk", "ACTIVE");

        assertThat(identity.deviceId()).isNull();
        assertThat(identity.secretVerifier()).isEqualTo("v");
        assertThat(identity.secretSalt()).isEqualTo("s");
        assertThat(identity.pendingVerifier()).isNull();
        assertThat(identity.hasPending()).isFalse();
        assertThat(identity.retired()).isFalse();
    }

    @Test
    void retiredAndPendingFlags() {
        DeviceIdentity retired = new DeviceIdentity(5L, "dk", 1, Device.RETIRED, "v", "s", "pk", "ACTIVE",
                null, null, null);
        DeviceIdentity pending = new DeviceIdentity(5L, "dk", 1, Device.ENABLED, "v", "s", "pk", "ACTIVE",
                "pv", "ps", "r-1");

        assertThat(retired.retired()).isTrue();
        assertThat(retired.enabled()).isFalse();
        assertThat(pending.hasPending()).isTrue();
        assertThat(pending.retired()).isFalse();
    }

    @Test
    void legacyCacheEntryHasNoVerifier() throws Exception {
        String legacy = "{\"deviceKey\":\"dk\",\"tenantId\":1,\"status\":\"ENABLED\",\"secretHash\":\"h\","
                + "\"secretSalt\":\"s\",\"productKey\":\"pk\"}";

        DeviceIdentity identity = new ObjectMapper().readValue(legacy, DeviceIdentity.class);

        assertThat(identity.secretVerifier()).isNull();
        assertThat(identity.tenantStatus()).isNull();
        assertThat(identity.tenantActive()).isTrue();
    }

    @Test
    void jsonRoundTripsWithoutHashFields() throws Exception {
        ObjectMapper json = new ObjectMapper();
        DeviceIdentity identity = new DeviceIdentity(5L, "dk", 1, Device.ENABLED, "v", "s", "pk", "ACTIVE",
                "pv", "ps", "r-1");

        String text = json.writeValueAsString(identity);

        assertThat(text).doesNotContain("secretHash").doesNotContain("pendingSecretHash")
                .doesNotContain("\"retired\"").doesNotContain("hasPending");
        assertThat(json.readValue(text, DeviceIdentity.class)).isEqualTo(identity);
    }

    @Test
    void gatewayDeviceIdRoundTripsAndDefaultsToNullForOldEntries() throws Exception {
        ObjectMapper json = new ObjectMapper();
        DeviceIdentity bound = new DeviceIdentity(5L, "dk", 1, Device.ENABLED, "v", "s", "pk", "ACTIVE",
                null, null, null, 42L);

        assertThat(bound.gatewayDeviceId()).isEqualTo(42L);
        assertThat(json.readValue(json.writeValueAsString(bound), DeviceIdentity.class)).isEqualTo(bound);
        // V0.4-D 之前写入的缓存条目没有该字段：读出为 null（直连）
        String old = "{\"deviceId\":5,\"deviceKey\":\"dk\",\"tenantId\":1,\"status\":\"ENABLED\","
                + "\"secretVerifier\":\"v\",\"secretSalt\":\"s\",\"productKey\":\"pk\",\"tenantStatus\":\"ACTIVE\"}";
        assertThat(json.readValue(old, DeviceIdentity.class).gatewayDeviceId()).isNull();
        // 11 参兼容构造
        assertThat(new DeviceIdentity(5L, "dk", 1, Device.ENABLED, "v", "s", "pk", "ACTIVE", null, null, null)
                .gatewayDeviceId()).isNull();
    }
}
