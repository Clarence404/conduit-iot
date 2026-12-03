package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.command.DownlinkCodec;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.system.ShadowSweepMapper;
import dev.conduit.server.thingmodel.ThingModelCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 影子重发清扫（V0.4-A2 spec 6.2 第 4 条）：在线、未确认、退避到期的设备才重发，退避按下发次数翻倍；离线、已拒绝当前版本、
 * 已确认的不发；两个清扫实例（时钟略有先后）并发执行，每台设备一轮只下发一次；每轮最多 batch 台。
 * 跨租户扫描会看到其他测试留下的影子行，断言只针对本测试的设备。测试期间停掉 Spring 管理的清扫线程。
 */
class ShadowResendSweeperIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    ShadowResendSweeper sweeper;

    @Autowired
    ShadowSweepMapper sweepMapper;

    @Autowired
    ShadowStore store;

    @Autowired
    ShadowPublisher publisher;

    @Autowired
    PresenceStore presence;

    @Autowired
    ThingModelCache thingModels;

    @Autowired
    DownlinkBusProperties downProps;

    @BeforeEach
    void stopBackgroundSweeper() {
        sweeper.stop();
    }

    @AfterEach
    void restartBackgroundSweeper() {
        sweeper.start();
    }

    private ShadowResendSweeper sweeper(int batch, Duration clockOffset) {
        ShadowProperties props = new ShadowProperties(Duration.ofSeconds(10), batch, Duration.ofSeconds(30),
                Duration.ofMinutes(10), Duration.ofSeconds(5));
        Clock clock = Clock.offset(Clock.system(ZoneOffset.UTC), clockOffset);
        return new ShadowResendSweeper(sweepMapper, store, publisher, presence, thingModels, props, clock);
    }

    /** 建设备（可写属性 powerLimit）与一行影子：当前版本 version、已确认 acked、期望 powerLimit = 60；online 时写在线状态。 */
    private TestDevice device(long tenantId, long version, long acked, boolean online) {
        TestDevice d = createDevice(tenantId, "ENABLED");
        insertProperty(d.productKey(), "powerLimit", "有功限值", "INT", "%", 0.0, 100.0, null, null);
        jdbc.update("update product_property set writable = true where identifier = 'powerLimit' "
                + "and product_id = (select id from product where product_key = ?)", d.productKey());
        String desired = "{\"powerLimit\":{\"value\":60,\"updatedAt\":1,\"updatedBy\":\"admin\",\"version\":%d}}"
                .formatted(version);
        jdbc.update("insert into device_shadow (tenant_id, device_id, desired, version, acked_version) "
                        + "select ?, id, cast(? as jsonb), ?, ? from device where device_key = ?",
                d.tenantId(), desired, version, acked, d.deviceKey());
        if (online) {
            presence.apply(d.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        }
        return d;
    }

    private List<DownlinkCommand> downlinkFor(String deviceKey) {
        if (!Boolean.TRUE.equals(redis.hasKey(downProps.streamKey()))) {
            return List.of();
        }
        return redis.opsForStream().range(downProps.streamKey(), Range.unbounded()).stream()
                .map(r -> {
                    Map<String, String> fields = new LinkedHashMap<>();
                    r.getValue().forEach((k, v) -> fields.put(String.valueOf(k), String.valueOf(v)));
                    return DownlinkCodec.fromFields(fields);
                })
                .filter(c -> c.deviceKey().equals(deviceKey)).toList();
    }

    private Map<String, Object> row(TestDevice d) {
        return jdbc.queryForMap("select s.last_sent_version, s.send_attempts from device_shadow s "
                + "join device dv on dv.id = s.device_id where dv.device_key = ?", d.deviceKey());
    }

    /** 把上次下发时间往前拨 seconds 秒（模拟退避时间已过）。 */
    private void ageLastSent(TestDevice d, long seconds) {
        jdbc.update("update device_shadow set last_sent_at = last_sent_at - make_interval(secs => ?) "
                + "where device_id = (select id from device where device_key = ?)", seconds, d.deviceKey());
    }

    @Test
    void resendsOnlineUnackedAfterBackoff() throws Exception {
        TestDevice d = device(defaultTenantId(), 2, 1, true);

        sweeper.runOnce();
        List<DownlinkCommand> first = downlinkFor(d.deviceKey());
        assertThat(first).hasSize(1);
        assertThat(first.getFirst().kind()).isEqualTo(DownlinkCommand.Kind.SHADOW);
        assertThat(JSON.readTree(first.getFirst().payload()).get("version").asLong()).isEqualTo(2);
        assertThat(row(d)).containsEntry("last_sent_version", 2L).containsEntry("send_attempts", 1);

        // 退避（30 秒）未到：不重发
        sweeper.runOnce();
        assertThat(downlinkFor(d.deviceKey())).hasSize(1);

        // 30 秒已过：重发，次数 2；下一档退避 60 秒
        ageLastSent(d, 31);
        sweeper.runOnce();
        assertThat(downlinkFor(d.deviceKey())).hasSize(2);
        assertThat(row(d)).containsEntry("send_attempts", 2);

        ageLastSent(d, 31);
        sweeper.runOnce();
        assertThat(downlinkFor(d.deviceKey())).hasSize(2);
        ageLastSent(d, 30);
        sweeper.runOnce();
        assertThat(downlinkFor(d.deviceKey())).hasSize(3);
        assertThat(row(d)).containsEntry("send_attempts", 3);
    }

    @Test
    void skipsOfflineAndRejected() {
        TestDevice offline = device(defaultTenantId(), 1, 0, false);
        TestDevice rejected = device(defaultTenantId(), 2, 1, true);
        jdbc.update("update device_shadow set rejected_version = 2, reject_code = 3 "
                + "where device_id = (select id from device where device_key = ?)", rejected.deviceKey());
        TestDevice acked = device(defaultTenantId(), 2, 2, true);
        TestDevice due = device(defaultTenantId(), 1, 0, true);

        sweeper.runOnce();

        assertThat(downlinkFor(offline.deviceKey())).isEmpty();
        assertThat(downlinkFor(rejected.deviceKey())).isEmpty();
        assertThat(downlinkFor(acked.deviceKey())).isEmpty();
        assertThat(downlinkFor(due.deviceKey())).hasSize(1);
        assertThat(row(offline).get("last_sent_version")).isNull();

        // 离线设备上线后，下一轮补发
        presence.apply(offline.deviceKey(), true, System.currentTimeMillis(), "10.0.0.2");
        sweeper.runOnce();
        assertThat(downlinkFor(offline.deviceKey())).hasSize(1);
    }

    @Test
    void skipsDisabledDeviceAndDisabledTenant() {
        TestDevice disabledDevice = device(defaultTenantId(), 1, 0, true);
        jdbc.update("update device set status = 'DISABLED' where device_key = ?", disabledDevice.deviceKey());
        long tenant = createTenant("shrd-");
        TestDevice inDisabledTenant = device(tenant, 1, 0, true);
        jdbc.update("update tenant set status = 'DISABLED' where id = ?", tenant);

        sweeper.runOnce();

        assertThat(downlinkFor(disabledDevice.deviceKey())).isEmpty();
        assertThat(downlinkFor(inDisabledTenant.deviceKey())).isEmpty();
        assertThat(row(disabledDevice).get("last_sent_version")).isNull();
        assertThat(row(inDisabledTenant).get("last_sent_version")).isNull();
        assertThat(sweepMapper.isSendable(disabledDevice.tenantId(), deviceId(disabledDevice))).isFalse();
        assertThat(sweepMapper.isSendable(tenant, deviceId(inDisabledTenant))).isFalse();

        // 重新启用后照常补发
        jdbc.update("update device set status = 'ENABLED' where device_key = ?", disabledDevice.deviceKey());
        jdbc.update("update tenant set status = 'ACTIVE' where id = ?", tenant);
        assertThat(sweepMapper.isSendable(tenant, deviceId(inDisabledTenant))).isTrue();
        sweeper.runOnce();
        assertThat(downlinkFor(disabledDevice.deviceKey())).hasSize(1);
        assertThat(downlinkFor(inDisabledTenant.deviceKey())).hasSize(1);
    }

    private long deviceId(TestDevice d) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
    }

    @Test
    void twoSweepersSendOncePerRound() throws Exception {
        long tenant = createTenant("shrs-");
        List<TestDevice> devices = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            devices.add(device(tenant, 1, 0, true));
        }
        ShadowResendSweeper a = sweeper(500, Duration.ZERO);
        ShadowResendSweeper b = sweeper(500, Duration.ofMillis(7));

        runConcurrently(a, b);
        for (TestDevice d : devices) {
            assertThat(downlinkFor(d.deviceKey())).as(d.deviceKey()).hasSize(1);
            assertThat(row(d)).containsEntry("send_attempts", 1);
        }

        // 退避到期后再并发一轮：每台恰好再发一次
        devices.forEach(d -> ageLastSent(d, 31));
        runConcurrently(a, b);
        for (TestDevice d : devices) {
            assertThat(downlinkFor(d.deviceKey())).as(d.deviceKey()).hasSize(2);
            assertThat(row(d)).containsEntry("send_attempts", 2);
        }
    }

    private static void runConcurrently(ShadowResendSweeper a, ShadowResendSweeper b) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            Future<ShadowResendSweeper.Result> fa = pool.submit(() -> {
                go.await();
                return a.runOnce();
            });
            Future<ShadowResendSweeper.Result> fb = pool.submit(() -> {
                go.await();
                return b.runOnce();
            });
            go.countDown();
            ShadowResendSweeper.Result ra = fa.get();
            ShadowResendSweeper.Result rb = fb.get();
            assertThat(ra.failed() + rb.failed()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void batchLimit() {
        long tenant = createTenant("shrb-");
        List<TestDevice> devices = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            devices.add(device(tenant, 1, 0, true));
        }
        ShadowResendSweeper small = sweeper(3, Duration.ZERO);

        ShadowResendSweeper.Result r = small.runOnce();

        assertThat(r.online()).isLessThanOrEqualTo(3);
        long sentToMine = devices.stream().filter(d -> !downlinkFor(d.deviceKey()).isEmpty()).count();
        assertThat(sentToMine).isLessThanOrEqualTo(3);
        assertThat(r.sent()).isLessThanOrEqualTo(3);

        // 多轮之后全部下发（每轮最多 3 台，先发从未下发过的）
        for (int i = 0; i < 20 && devices.stream().anyMatch(d -> downlinkFor(d.deviceKey()).isEmpty()); i++) {
            small.runOnce();
        }
        assertThat(devices).allSatisfy(d -> assertThat(downlinkFor(d.deviceKey())).hasSize(1));
    }
}
