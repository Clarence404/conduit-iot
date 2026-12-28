package dev.conduit.server.overview;

import dev.conduit.server.alarm.AlarmService;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.overview.HomeDtos.AttentionDevice;
import dev.conduit.server.overview.HomeDtos.Point;
import dev.conduit.server.overview.HomeDtos.Reason;
import dev.conduit.server.overview.HomeDtos.Uplink;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** 首页的纯计算部分：需要关注的设备的名额与去重、上报条数的切段与同比、告警按天补零。 */
class HomeServiceTest {

    /** 北京时间 12-28 10:30：今天已经过完 10 个小时。 */
    private static final Instant NOW = Instant.parse("2026-12-28T02:30:00Z");
    private static final long HOUR = 3_600_000L;

    private final AlarmService alarms = mock(AlarmService.class);
    private final UplinkStats uplink = spy(new UplinkStats(mock(StringRedisTemplate.class), Clock.fixed(NOW, ZoneOffset.UTC)));
    private final HomeService service = new HomeService(mock(TenantDevices.class), mock(ProductMapper.class), mock(SiteMapper.class),
            alarms, uplink, Clock.fixed(NOW, ZoneOffset.UTC));

    private static List<AttentionDevice> items(Reason reason, String... keys) {
        return java.util.Arrays.stream(keys).map(k -> new AttentionDevice(k, k, null, reason, null, null)).toList();
    }

    private static List<String> keys(List<AttentionDevice> list) {
        return list.stream().map(AttentionDevice::deviceKey).toList();
    }

    @Test
    void offlineDevicesDoNotCrowdOutTheRest() {
        assertThat(keys(HomeService.pick(items(Reason.OFFLINE, "a", "b", "c", "d", "e", "f"), items(Reason.NEVER_REPORTED, "n"),
                items(Reason.FREQUENT_ALARMS, "x", "y")))).containsExactly("a", "b", "c", "n", "x");
        assertThat(keys(HomeService.pick(items(Reason.OFFLINE, "a", "b", "c", "d", "e", "f"), List.of(), List.of())))
                .containsExactly("a", "b", "c", "d", "e");
        // 离线且告警频繁的只出现一次，按离线列出
        List<AttentionDevice> both = HomeService.pick(items(Reason.OFFLINE, "a"), List.of(), items(Reason.FREQUENT_ALARMS, "a", "b"));
        assertThat(both).extracting(AttentionDevice::reason).containsExactly(Reason.OFFLINE, Reason.FREQUENT_ALARMS);
        assertThat(HomeService.pick(List.of(), List.of(), List.of())).isEmpty();
    }

    private Uplink uplink(List<Long> counts) {
        doReturn(counts).when(uplink).read(eq(7L), anyLong(), anyInt());
        return TenantContext.callAs(7L, () -> service.activity().uplink());
    }

    @Test
    void comparesOnlyCompletedHours() {
        // 昨天 0 点到现在共 35 个小时：昨天 24 个、今天已过完 10 个、当前 1 个
        List<Long> counts = IntStream.range(0, 35).mapToObj(i -> i < 24 ? 100L : i < 34 ? 110L : 5L).toList();
        Uplink u = uplink(counts);

        assertThat(u.today()).isEqualTo(1105);
        assertThat(u.todayDone()).isEqualTo(1100);
        assertThat(u.yesterdaySameTime()).isEqualTo(1000);
        assertThat(u.hours()).hasSize(24);
        long current = NOW.toEpochMilli() / HOUR * HOUR;
        assertThat(u.hours().getLast()).isEqualTo(new Point(current, 5L));
        assertThat(u.hours().getFirst()).isEqualTo(new Point(current - 23 * HOUR, 100L));
    }

    @Test
    void missingHoursStayNullAndDisableTheComparison() {
        List<Long> counts = new ArrayList<>(Collections.nCopies(33, null));
        counts.addAll(List.of(40L, 2L));
        Uplink u = uplink(counts);

        assertThat(u.today()).isEqualTo(42);
        assertThat(u.todayDone()).isNull();
        assertThat(u.yesterdaySameTime()).isNull();
        assertThat(u.hours().getFirst().count()).isNull();

        assertThat(uplink(new ArrayList<>(Collections.nCopies(35, null))).today()).isNull();
    }

    @Test
    void redisFailureHidesOnlyTheUplink() {
        doThrow(new RedisConnectionFailureException("down")).when(uplink).read(anyLong(), anyLong(), anyInt());
        long today = Math.floorDiv(NOW.toEpochMilli() + 8 * HOUR, 24 * HOUR);
        when(alarms.openedByDay(anyLong(), eq(28_800L))).thenReturn(Map.of(today, 6L, today - 6, 5L));

        HomeDtos.ActivityView v = TenantContext.callAs(7L, service::activity);

        assertThat(v.uplink()).isNull();
        assertThat(v.alarms()).extracting(Point::count).containsExactly(5L, 0L, 0L, 0L, 0L, 0L, 6L);
        assertThat(Instant.ofEpochMilli(v.alarms().getLast().at())).isEqualTo(Instant.parse("2026-12-27T16:00:00Z"));
    }
}
