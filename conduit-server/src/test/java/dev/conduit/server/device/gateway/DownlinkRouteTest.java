package dev.conduit.server.device.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link DownlinkRoute} 与 {@link DownlinkRouter}（V0.4-D spec 8）：直连路由不改 topic 与报文；经网关路由拼网关的
 * {@code down/sub/*} 并在报文末尾加 deviceKey；按在线来源选路由，离线与直连走直连，网关身份不存在退回直连。
 */
class DownlinkRouteTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PresenceStore presence = mock(PresenceStore.class);
    private final DeviceIdentityLookup identities = mock(DeviceIdentityLookup.class);
    private final DownlinkRouter router = new DownlinkRouter(presence, identities);

    private static DeviceIdentity gateway(String dk, String pk) {
        return gateway(dk, pk, 1L);
    }

    private static DeviceIdentity gateway(String dk, String pk, long tenantId) {
        return new DeviceIdentity(9L, dk, tenantId, "ENABLED", "v", "s", pk, "ACTIVE", null, null, null, null);
    }

    private static DeviceIdentity child(String dk, long tenantId, Long gatewayId) {
        return new DeviceIdentity(5L, dk, tenantId, "ENABLED", "v", "s", "meter-pk", "ACTIVE", null, null, null,
                gatewayId);
    }

    private static Optional<Presence> viaGw(String gw) {
        return Optional.of(new Presence(true, 1L, "", PresenceStore.viaGateway(gw)));
    }

    @Test
    void directRouteKeepsTopicAndPayload() {
        String payload = "{\"id\":\"c-1\",\"ts\":1}";
        assertThat(DownlinkRoute.DIRECT.topic("down/service")).isNull();
        assertThat(DownlinkRoute.DIRECT.payload(payload, "m1", JSON)).isSameAs(payload);
        assertThat(DownlinkRoute.DIRECT.viaGateway()).isFalse();
    }

    @Test
    void gatewayRouteUsesSubTopicAndAppendsDeviceKey() {
        DownlinkRoute r = DownlinkRoute.viaGateway("gw-pk", "gw-1");
        assertThat(r.topic("down/service")).isEqualTo("conduit/gw-pk/gw-1/down/sub/service");
        assertThat(r.topic("down/shadow")).isEqualTo("conduit/gw-pk/gw-1/down/sub/shadow");
        assertThat(r.payload("{\"id\":\"c-1\",\"params\":{\"a\":1},\"ts\":1}", "m1", JSON))
                .isEqualTo("{\"id\":\"c-1\",\"params\":{\"a\":1},\"ts\":1,\"deviceKey\":\"m1\"}");
    }

    @Test
    void gatewayPayloadKeepsNumericTextVerbatim() {
        DownlinkRoute r = DownlinkRoute.viaGateway("gw-pk", "gw-1");
        String payload = "{\"id\":\"c-1\",\"params\":{\"u\":220.10,\"eps\":1e-7,\"big\":12345678901234567890},\"ts\":1}";
        assertThat(r.payload(payload, "m1", JSON)).isEqualTo(
                "{\"id\":\"c-1\",\"params\":{\"u\":220.10,\"eps\":1e-7,\"big\":12345678901234567890},\"ts\":1,"
                        + "\"deviceKey\":\"m1\"}");
        assertThat(r.payload("{}", "m1", JSON)).isEqualTo("{\"deviceKey\":\"m1\"}");
    }

    @Test
    void routerPicksGatewayOnlyWhenOnlineViaGatewayAndStillBound() {
        when(identities.findForDownlink("gw-1")).thenReturn(Optional.of(gateway("gw-1", "gw-pk")));

        assertThat(router.forPresence(viaGw("gw-1"), "m1", 1L, 9L)).isEqualTo(DownlinkRoute.viaGateway("gw-pk", "gw-1"));
        assertThat(router.forPresence(Optional.of(new Presence(true, 1L, "")), "m1", 1L, 9L))
                .isEqualTo(DownlinkRoute.DIRECT);
        assertThat(router.forPresence(Optional.of(new Presence(false, 1L, "", PresenceStore.viaGateway("gw-1"))),
                "m1", 1L, 9L)).isEqualTo(DownlinkRoute.DIRECT);
        assertThat(router.forPresence(Optional.empty(), "m1", 1L, 9L)).isEqualTo(DownlinkRoute.DIRECT);
    }

    @Test
    void unboundButStillOnlineViaOldGatewayFallsBackToDirect() {
        // 解绑后写出的下线失败：在线状态仍是「经 gw-1」，但子设备已未绑定 / 改绑到别的网关
        when(identities.findForDownlink("gw-1")).thenReturn(Optional.of(gateway("gw-1", "gw-pk")));

        assertThat(router.forPresence(viaGw("gw-1"), "m1", 1L, null)).isEqualTo(DownlinkRoute.DIRECT);
        assertThat(router.forPresence(viaGw("gw-1"), "m1", 1L, 77L)).isEqualTo(DownlinkRoute.DIRECT);
    }

    @Test
    void gatewayKeyReusedByAnotherTenantFallsBackToDirect() {
        // 网关被删除、Key 被租户 2 的新设备复用：不能按它的 productKey 拼 topic
        when(identities.findForDownlink("gw-1")).thenReturn(Optional.of(gateway("gw-1", "other-pk", 2L)));

        assertThat(router.forPresence(viaGw("gw-1"), "m1", 1L, 9L)).isEqualTo(DownlinkRoute.DIRECT);
    }

    @Test
    void disabledOrRetiredGatewayOrInactiveTenantFallsBackToDirect() {
        // 终审 I2：网关停用 / 退役、或网关所在租户停用时不再经它下发
        for (String status : new String[]{"DISABLED", "RETIRED"}) {
            when(identities.findForDownlink("gw-1")).thenReturn(Optional.of(
                    new DeviceIdentity(9L, "gw-1", 1L, status, "v", "s", "gw-pk", "ACTIVE", null, null, null, null)));
            assertThat(router.forPresence(viaGw("gw-1"), "m1", 1L, 9L)).isEqualTo(DownlinkRoute.DIRECT);
        }
        when(identities.findForDownlink("gw-1")).thenReturn(Optional.of(
                new DeviceIdentity(9L, "gw-1", 1L, "ENABLED", "v", "s", "gw-pk", "DISABLED", null, null, null, null)));
        assertThat(router.forPresence(viaGw("gw-1"), "m1", 1L, 9L)).isEqualTo(DownlinkRoute.DIRECT);
    }

    @Test
    void currentChecksBindingFromChildIdentity() {
        when(presence.get("m1")).thenReturn(viaGw("gw-1"));
        when(identities.findForDownlink("gw-1")).thenReturn(Optional.of(gateway("gw-1", "gw-pk")));
        when(identities.findForDownlink("m1")).thenReturn(Optional.of(child("m1", 1L, 9L)));
        assertThat(router.current("m1")).isEqualTo(DownlinkRoute.viaGateway("gw-pk", "gw-1"));

        when(identities.findForDownlink("m1")).thenReturn(Optional.of(child("m1", 1L, null)));
        assertThat(router.current("m1")).isEqualTo(DownlinkRoute.DIRECT);

        when(identities.findForDownlink("m1")).thenReturn(Optional.empty());
        assertThat(router.current("m1")).isEqualTo(DownlinkRoute.DIRECT);
    }

    @Test
    void directDevicesNeverLookUpIdentities() {
        when(presence.get("d1")).thenReturn(Optional.of(new Presence(true, 1L, "")));

        assertThat(router.current("d1")).isEqualTo(DownlinkRoute.DIRECT);
        verify(identities, never()).findForDownlink(anyString());
    }

    @Test
    void missingGatewayIdentityFallsBackToDirect() {
        when(identities.findForDownlink("gone")).thenReturn(Optional.empty());

        assertThat(router.forPresence(viaGw("gone"), "m1", 1L, 9L)).isEqualTo(DownlinkRoute.DIRECT);
    }

    @Test
    void onlineViaGatewayOnlyForOnlineGatewaySource() {
        assertThat(DownlinkRouter.onlineViaGateway(
                Optional.of(new Presence(true, 1L, "", PresenceStore.viaGateway("gw-1"))))).isTrue();
        assertThat(DownlinkRouter.onlineViaGateway(Optional.of(new Presence(true, 1L, "")))).isFalse();
        assertThat(DownlinkRouter.onlineViaGateway(
                Optional.of(new Presence(false, 1L, "", PresenceStore.viaGateway("gw-1"))))).isFalse();
        assertThat(DownlinkRouter.onlineViaGateway(Optional.empty())).isFalse();
        assertThat(PresenceStore.gatewayKeyOf("gateway:")).isNull();
        assertThat(PresenceStore.gatewayKeyOf(null)).isNull();
    }
}
