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
        return new DeviceIdentity(9L, dk, 1L, "ENABLED", "v", "s", pk, "ACTIVE", null, null, null, null);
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
    void routerPicksGatewayOnlyWhenOnlineViaGateway() {
        when(identities.findForDownlink("gw-1")).thenReturn(Optional.of(gateway("gw-1", "gw-pk")));

        assertThat(router.forPresence(Optional.of(new Presence(true, 1L, "", PresenceStore.viaGateway("gw-1")))))
                .isEqualTo(DownlinkRoute.viaGateway("gw-pk", "gw-1"));
        assertThat(router.forPresence(Optional.of(new Presence(true, 1L, "")))).isEqualTo(DownlinkRoute.DIRECT);
        assertThat(router.forPresence(Optional.of(new Presence(false, 1L, "", PresenceStore.viaGateway("gw-1")))))
                .isEqualTo(DownlinkRoute.DIRECT);
        assertThat(router.forPresence(Optional.empty())).isEqualTo(DownlinkRoute.DIRECT);
    }

    @Test
    void directDevicesNeverLookUpGatewayIdentity() {
        when(presence.get("d1")).thenReturn(Optional.of(new Presence(true, 1L, "")));

        assertThat(router.current("d1")).isEqualTo(DownlinkRoute.DIRECT);
        verify(identities, never()).findForDownlink(anyString());
    }

    @Test
    void missingGatewayIdentityFallsBackToDirect() {
        when(identities.findForDownlink("gone")).thenReturn(Optional.empty());

        assertThat(router.forGateway("gone")).isEqualTo(DownlinkRoute.DIRECT);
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
