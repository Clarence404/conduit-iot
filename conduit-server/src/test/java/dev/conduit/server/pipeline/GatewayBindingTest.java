package dev.conduit.server.pipeline;

import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.device.DeviceIdentity;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 子设备绑定校验（spec 6.3）的单元测试：直连消息原样返回；经网关的消息逐条校验子设备的网关 id、网关启用、租户启用；
 * 下线消息只要求子设备与网关同租户；发送报告不校验。
 */
class GatewayBindingTest {

    private static final long GW_ID = 900L;

    private final Map<String, DeviceIdentity> ids = new HashMap<>();

    private static DeviceIdentity device(long id, String dk, long tenant, String status, String pk, String tenantStatus,
                                         Long gatewayId) {
        return new DeviceIdentity(id, dk, tenant, status, "v", "s", pk, tenantStatus, null, null, null, gatewayId);
    }

    private static RawMessage viaGateway(String child, MessageType type) {
        return new RawMessage(null, child, type, new byte[0], 1L,
                Map.of("gateway", "gw", "gatewayProductKey", "gw-pk", "topic", "t"));
    }

    private void standardSetup() {
        ids.put("gw", device(GW_ID, "gw", 1L, "ENABLED", "gw-pk", "ACTIVE", null));
        ids.put("m1", device(1L, "m1", 1L, "ENABLED", "meter-pk", "ACTIVE", GW_ID));
    }

    private static void assertNotBound(Runnable r) {
        assertThatThrownBy(r::run).isInstanceOf(DecodeException.class)
                .satisfies(e -> assertThat(((DecodeException) e).reason()).isEqualTo(DeadReason.SUB_DEVICE_NOT_BOUND));
    }

    @Test
    void directMessageIsReturnedUnchanged() {
        RawMessage m = new RawMessage("pk", "d1", MessageType.PROPERTY, new byte[0], 1L, Map.of());
        assertThat(GatewayBinding.verify(m, Map.of())).isSameAs(m);
        assertThat(GatewayBinding.gatewayKey(m)).isNull();
    }

    @Test
    void boundChildGetsProductKeyFromIdentity() {
        standardSetup();
        RawMessage out = GatewayBinding.verify(viaGateway("m1", MessageType.PROPERTY), ids);
        assertThat(out.productKey()).isEqualTo("meter-pk");
        assertThat(out.deviceKey()).isEqualTo("m1");
        assertThat(out.attributes()).containsEntry("gateway", "gw");
    }

    @Test
    void unknownChildOrGatewayIsNotBound() {
        standardSetup();
        assertNotBound(() -> GatewayBinding.verify(viaGateway("ghost", MessageType.PROPERTY), ids));
        ids.remove("gw");
        assertNotBound(() -> GatewayBinding.verify(viaGateway("m1", MessageType.PROPERTY), ids));
    }

    @Test
    void childBoundElsewhereOrUnboundIsNotBound() {
        standardSetup();
        ids.put("m2", device(2L, "m2", 1L, "ENABLED", "meter-pk", "ACTIVE", 901L));
        ids.put("m3", device(3L, "m3", 1L, "ENABLED", "meter-pk", "ACTIVE", null));
        assertNotBound(() -> GatewayBinding.verify(viaGateway("m2", MessageType.PROPERTY), ids));
        assertNotBound(() -> GatewayBinding.verify(viaGateway("m3", MessageType.COMMAND_REPLY), ids));
    }

    @Test
    void disabledOrRetiredGatewayAndDisabledTenantAreNotBound() {
        standardSetup();
        ids.put("gw", device(GW_ID, "gw", 1L, "DISABLED", "gw-pk", "ACTIVE", null));
        assertNotBound(() -> GatewayBinding.verify(viaGateway("m1", MessageType.PROPERTY), ids));
        ids.put("gw", device(GW_ID, "gw", 1L, "RETIRED", "gw-pk", "ACTIVE", null));
        assertNotBound(() -> GatewayBinding.verify(viaGateway("m1", MessageType.PRESENCE_CONNECTED), ids));
        ids.put("gw", device(GW_ID, "gw", 1L, "ENABLED", "gw-pk", "DISABLED", null));
        assertNotBound(() -> GatewayBinding.verify(viaGateway("m1", MessageType.SHADOW), ids));
    }

    @Test
    void crossTenantIsNotBound() {
        standardSetup();
        // 设备 id 全局唯一、组合外键已保证同租户；这里防御性地再比一次租户
        ids.put("m1", device(1L, "m1", 2L, "ENABLED", "meter-pk", "ACTIVE", GW_ID));
        assertNotBound(() -> GatewayBinding.verify(viaGateway("m1", MessageType.PROPERTY), ids));
    }

    @Test
    void disabledChildPassesBindingSoCallerReportsDeviceDisabled() {
        standardSetup();
        ids.put("m1", device(1L, "m1", 1L, "DISABLED", "meter-pk", "ACTIVE", GW_ID));
        assertThat(GatewayBinding.verify(viaGateway("m1", MessageType.PROPERTY), ids).productKey())
                .isEqualTo("meter-pk");
    }

    @Test
    void disconnectOnlyNeedsSameTenant() {
        standardSetup();
        // 已解绑：旧网关的下线仍生效
        ids.put("m1", device(1L, "m1", 1L, "ENABLED", "meter-pk", "ACTIVE", null));
        assertThat(GatewayBinding.verify(viaGateway("m1", MessageType.PRESENCE_DISCONNECTED), ids).productKey())
                .isEqualTo("meter-pk");
        // 网关停用后的下线也生效（只撤销经该网关的在线）
        ids.put("gw", device(GW_ID, "gw", 1L, "DISABLED", "gw-pk", "ACTIVE", null));
        assertThat(GatewayBinding.verify(viaGateway("m1", MessageType.PRESENCE_DISCONNECTED), ids)).isNotNull();
        // 跨租户、子设备或网关不存在不接受
        ids.put("m9", device(9L, "m9", 2L, "ENABLED", "meter-pk", "ACTIVE", null));
        assertNotBound(() -> GatewayBinding.verify(viaGateway("m9", MessageType.PRESENCE_DISCONNECTED), ids));
        assertNotBound(() -> GatewayBinding.verify(viaGateway("ghost", MessageType.PRESENCE_DISCONNECTED), ids));
        // 网关已删除（Key 进保留表、永不复用）：删除网关后为子设备写出的下线照常生效，只能撤销经该网关的在线
        ids.remove("gw");
        assertThat(GatewayBinding.verify(viaGateway("m1", MessageType.PRESENCE_DISCONNECTED), ids).productKey())
                .isEqualTo("meter-pk");
    }

    @Test
    void dispatchReportIsNotChecked() {
        RawMessage m = viaGateway("m1", MessageType.COMMAND_DISPATCH);
        assertThat(GatewayBinding.verify(m, Map.of())).isSameAs(m);
    }

    @Test
    void identityKeysIncludeGateway() {
        Set<String> keys = new LinkedHashSet<>();
        GatewayBinding.collectKeys(viaGateway("m1", MessageType.PROPERTY), keys);
        GatewayBinding.collectKeys(new RawMessage("pk", "d1", MessageType.PROPERTY, new byte[0], 1L, Map.of()), keys);
        assertThat(keys).containsExactly("m1", "gw", "d1");
        assertThat(GatewayBinding.hasIdentities(viaGateway("m1", MessageType.PROPERTY), Map.of("m1",
                device(1L, "m1", 1L, "ENABLED", "p", "ACTIVE", null)))).isFalse();
    }
}
