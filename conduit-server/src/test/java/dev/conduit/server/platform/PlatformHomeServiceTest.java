package dev.conduit.server.platform;

import dev.conduit.server.platform.PlatformDtos.AttentionReason;
import dev.conduit.server.platform.PlatformDtos.TenantAttention;
import dev.conduit.server.platform.PlatformDtos.TenantStatus;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 需要关注的租户：排序、离线比例的门槛、停用的不列、一个租户只出现一次、最多 5 个。 */
class PlatformHomeServiceTest {

    private static TenantStatus tenant(String code, boolean active, int devices, int enabled, Integer online, long critical) {
        return new TenantStatus(code, code, active, devices, enabled, online, 0L, critical, critical);
    }

    @Test
    void ordersByUrgencyAndListsEachTenantOnce() {
        List<TenantAttention> list = PlatformHomeService.attention(List.of(
                tenant("few-offline", true, 100, 100, 90, 0),
                tenant("many-offline", true, 100, 100, 50, 0),
                tenant("more-offline", true, 1000, 1000, 100, 0),
                tenant("critical", true, 10, 10, 0, 3),
                tenant("empty", true, 0, 0, 0, 0),
                tenant("disabled", false, 10, 10, 0, 9)));

        assertThat(list).containsExactly(
                new TenantAttention("critical", "critical", AttentionReason.CRITICAL_ALARMS, 3),
                new TenantAttention("more-offline", "more-offline", AttentionReason.DEVICES_OFFLINE, 900),
                new TenantAttention("many-offline", "many-offline", AttentionReason.DEVICES_OFFLINE, 50),
                new TenantAttention("empty", "empty", AttentionReason.NO_DEVICES, 0));
    }

    @Test
    void unknownPresenceIsNotReportedAsOffline() {
        assertThat(PlatformHomeService.attention(List.of(tenant("a", true, 10, 10, null, 0)))).isEmpty();
    }

    @Test
    void listsAtMostFive() {
        assertThat(PlatformHomeService.attention(java.util.stream.IntStream.range(0, 9)
                .mapToObj(i -> tenant("t" + i, true, 0, 0, 0, 0)).toList())).hasSize(5);
    }
}
