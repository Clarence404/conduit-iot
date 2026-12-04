package dev.conduit.server.ota;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.pipeline.PipelineProcessor;
import dev.conduit.server.pipeline.PipelineProperties;
import dev.conduit.server.pipeline.PipelineRunner;
import dev.conduit.server.support.IntegrationTestBase;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * OTA 上报的上行全链路（V0.4-C spec 4.2、4.3）：经真实上行总线与流水线处理 {@code up/ota}（MessageType.OTA），改写 PostgreSQL 中的
 * 升级记录与设备固件版本。覆盖：进度推进 IN_PROGRESS 且百分比不回退；FAILED 步骤使升级失败；inform 目标版本判成功（含早于任何进度、
 * 改写 TIMED_OUT 并置 late_result）；迟到的进度不改字段；其他版本只更新设备；同版本 inform 不写库；按批每租户两条语句；
 * 伪造他人升级 id 进 UNKNOWN_UPGRADE；不合法进 INVALID_OTA；数据库不可用时保持未 ACK、恢复后经认领重投处理。
 */
class OtaUplinkIT extends IntegrationTestBase {

    /** 只统计测试线程上、涉及固件版本或升级表的 SQL 语句（经 StatementHandler.prepare，每条语句一次）。 */
    @Intercepts(@Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class}))
    static final class StatementCounter implements Interceptor {
        static final StatementCounter INSTANCE = new StatementCounter();
        final AtomicInteger count = new AtomicInteger();
        volatile Thread watched;

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            if (Thread.currentThread() == watched) {
                String sql = ((StatementHandler) invocation.getTarget()).getBoundSql().getSql();
                if (sql.contains("firmware_version") || sql.contains("device_ota_upgrade")) {
                    count.incrementAndGet();
                }
            }
            return invocation.proceed();
        }
    }

    private static volatile boolean counterRegistered;

    @Autowired
    MessageBus bus;

    @Autowired
    PipelineRunner runner;

    @Autowired
    PipelineProcessor processor;

    @Autowired
    PipelineProperties pipelineProps;

    @Autowired
    OtaUpgradeSweeper sweeper;

    @Autowired
    SqlSessionFactory sqlSessionFactory;

    TestDevice device;

    @BeforeEach
    void setUp() {
        sweeper.stop();
        device = createDevice(defaultTenantId(), "ENABLED");
        drain();
    }

    /** 恢复 setUp 里停掉的清扫线程，避免影响同一 Spring 上下文里的后续测试。 */
    @AfterEach
    void restartSweeper() {
        StatementCounter.INSTANCE.watched = null;
        sweeper.start();
    }

    private void drain() {
        while (runner.claimOnce() > 0) {
            // keep draining
        }
        while (runner.pollOnce() > 0) {
            // keep draining
        }
    }

    private void process() {
        while (runner.pollOnce() > 0) {
            // 处理完本测试发布的全部消息
        }
    }

    private long deviceId(TestDevice d) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
    }

    /** 直接写库预置一次升级（无固件包），返回升级 id。 */
    private String upgrade(TestDevice d, String state, String target) {
        String id = "u-" + unique("T").toUpperCase();
        jdbc.update("""
                insert into device_ota_upgrade (id, tenant_id, device_id, target_version, state, token_hash,
                                                created_by_name, notified_at, expires_at, reason, finished_at)
                values (?, ?, ?, ?, ?, repeat('0', 64), '测试员', now(), now() + interval '1 hour', ?, ?)
                """, id, d.tenantId(), deviceId(d), target, state,
                "TIMED_OUT".equals(state) ? "NO_ACK" : null,
                OtaUpgrade.ACTIVE_STATES.contains(state) ? null : Timestamp.from(Instant.now()));
        return id;
    }

    private void setFirmware(TestDevice d, String version, Instant changedAt) {
        jdbc.update("update device set firmware_version = ?, firmware_changed_at = ? where device_key = ?",
                version, changedAt == null ? null : Timestamp.from(changedAt), d.deviceKey());
    }

    private String publish(TestDevice d, String json) {
        return bus.publish(new RawMessage(d.productKey(), d.deviceKey(), MessageType.OTA,
                json.getBytes(StandardCharsets.UTF_8), System.currentTimeMillis(), Map.of()));
    }

    private String progress(TestDevice d, String id, String step, Integer percent) {
        return publish(d, "{\"method\":\"progress\",\"id\":\"" + id + "\",\"step\":\"" + step + "\""
                + (percent == null ? "" : ",\"percent\":" + percent) + "}");
    }

    private String inform(TestDevice d, String version) {
        return publish(d, "{\"method\":\"inform\",\"version\":\"" + version + "\"}");
    }

    private Map<String, Object> row(String id) {
        return jdbc.queryForMap("select state, step, percent, progress_at, finished_at, late_result, device_code, "
                + "device_message, reason from device_ota_upgrade where id = ?", id);
    }

    private Map<String, Object> firmware(TestDevice d) {
        return jdbc.queryForMap("select firmware_version, firmware_changed_at from device where device_key = ?",
                d.deviceKey());
    }

    private Optional<String> deadReason(String originalId) {
        return redis.opsForStream().range("test:dead", Range.unbounded()).stream()
                .filter(r -> originalId.equals(r.getValue().get("originalId")))
                .map(MapRecord::getValue)
                .map(v -> (String) v.get("reason"))
                .findFirst();
    }

    private long pendingCount() {
        return redis.opsForStream().pending("test:up", pipelineProps.group()).getTotalPendingMessages();
    }

    @Test
    void progressMovesToInProgress() {
        String u = upgrade(device, "NOTIFIED", "1.2.0");

        String msg = progress(device, u, "DOWNLOADING", 30);
        process();

        Map<String, Object> r = row(u);
        assertThat(r).containsEntry("state", "IN_PROGRESS").containsEntry("step", "DOWNLOADING");
        assertThat(((Number) r.get("percent")).intValue()).isEqualTo(30);
        assertThat(r.get("progress_at")).isNotNull();
        assertThat(r.get("finished_at")).isNull();
        assertThat(deadReason(msg)).isEmpty();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void percentNeverGoesBack() {
        String u = upgrade(device, "NOTIFIED", "1.2.0");

        progress(device, u, "DOWNLOADING", 60);
        process();
        progress(device, u, "VERIFYING", 20);
        process();
        Map<String, Object> r = row(u);
        assertThat(r).containsEntry("state", "IN_PROGRESS").containsEntry("step", "VERIFYING");
        assertThat(((Number) r.get("percent")).intValue()).isEqualTo(60);

        // 不带 percent 的进度不清空已有百分比；同 step 重复报文幂等
        progress(device, u, "INSTALLING", null);
        progress(device, u, "INSTALLING", null);
        process();
        r = row(u);
        assertThat(r).containsEntry("state", "IN_PROGRESS").containsEntry("step", "INSTALLING");
        assertThat(((Number) r.get("percent")).intValue()).isEqualTo(60);
        assertThat(pendingCount()).isZero();
    }

    @Test
    void failedStepFailsUpgrade() {
        String u = upgrade(device, "IN_PROGRESS", "1.2.0");

        publish(device, "{\"method\":\"progress\",\"id\":\"" + u + "\",\"step\":\"FAILED\",\"code\":4,"
                + "\"message\":\"校验失败\"}");
        process();

        Map<String, Object> r = row(u);
        assertThat(r).containsEntry("state", "FAILED").containsEntry("device_code", 4)
                .containsEntry("device_message", "校验失败");
        assertThat(r.get("finished_at")).isNotNull();

        // 已结束的升级：之后的进度不改字段、不进死信
        String late = progress(device, u, "DOWNLOADING", 10);
        process();
        assertThat(row(u)).containsEntry("state", "FAILED");
        assertThat(deadReason(late)).isEmpty();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void informWithTargetSucceeds() {
        setFirmware(device, "1.0.0", Instant.now().minusSeconds(86_400));
        String u = upgrade(device, "IN_PROGRESS", "1.2.0");
        Instant before = Instant.now().minusSeconds(5);

        String msg = inform(device, "1.2.0");
        process();

        Map<String, Object> r = row(u);
        assertThat(r).containsEntry("state", "SUCCEEDED").containsEntry("late_result", false);
        assertThat(r.get("finished_at")).isNotNull();
        Map<String, Object> fw = firmware(device);
        assertThat(fw).containsEntry("firmware_version", "1.2.0");
        assertThat(((Timestamp) fw.get("firmware_changed_at")).toInstant()).isAfter(before);
        assertThat(deadReason(msg)).isEmpty();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void informBeforeProgressSucceeds() {
        String u = upgrade(device, "NOTIFIED", "1.2.0");

        inform(device, "1.2.0");
        process();

        assertThat(row(u)).containsEntry("state", "SUCCEEDED").containsEntry("late_result", false);
        assertThat(firmware(device)).containsEntry("firmware_version", "1.2.0");
    }

    @Test
    void lateProgressAfterSuccessIgnored() {
        String u = upgrade(device, "NOTIFIED", "1.2.0");
        inform(device, "1.2.0");
        process();
        Map<String, Object> succeeded = row(u);

        String late = progress(device, u, "INSTALLING", 90);
        String lateFail = publish(device, "{\"method\":\"progress\",\"id\":\"" + u + "\",\"step\":\"FAILED\",\"code\":1}");
        process();

        assertThat(row(u)).isEqualTo(succeeded);
        assertThat(deadReason(late)).isEmpty();
        assertThat(deadReason(lateFail)).isEmpty();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void timedOutRewrittenBySuccessWithLateFlag() {
        String u = upgrade(device, "TIMED_OUT", "1.2.0");

        inform(device, "1.2.0");
        process();

        Map<String, Object> r = row(u);
        assertThat(r).containsEntry("state", "SUCCEEDED").containsEntry("late_result", true);
        assertThat(r.get("finished_at")).isNotNull();

        // 再次 inform 不再改写
        Object finishedAt = r.get("finished_at");
        inform(device, "1.2.0");
        process();
        assertThat(row(u)).containsEntry("state", "SUCCEEDED").containsEntry("finished_at", finishedAt);
    }

    @Test
    void olderTimedOutNotRewrittenWhenNewerUpgradeExists() {
        String old = upgrade(device, "TIMED_OUT", "1.2.0");
        jdbc.update("update device_ota_upgrade set created_at = now() - interval '10 minutes' where id = ?", old);
        // 之后对同一目标又发起过一次升级并已成功
        String newer = upgrade(device, "SUCCEEDED", "1.2.0");

        inform(device, "1.2.0");
        process();

        assertThat(row(old)).containsEntry("state", "TIMED_OUT").containsEntry("late_result", false);
        assertThat(row(newer)).containsEntry("state", "SUCCEEDED");

        // 新的一次仍在进行中：新的改为成功，旧的 TIMED_OUT 依然不动
        TestDevice other = createDevice(defaultTenantId(), "ENABLED");
        String old2 = upgrade(other, "TIMED_OUT", "1.2.0");
        jdbc.update("update device_ota_upgrade set created_at = now() - interval '10 minutes' where id = ?", old2);
        String active = upgrade(other, "IN_PROGRESS", "1.2.0");
        inform(other, "1.2.0");
        process();
        assertThat(row(old2)).containsEntry("state", "TIMED_OUT").containsEntry("late_result", false);
        assertThat(row(active)).containsEntry("state", "SUCCEEDED").containsEntry("late_result", false);
    }

    @Test
    void informWithOtherVersionOnlyUpdatesDevice() {
        setFirmware(device, "1.0.0", null);
        String u = upgrade(device, "NOTIFIED", "1.2.0");
        String failed = upgrade(createDevice(defaultTenantId(), "ENABLED"), "FAILED", "1.1.0");

        inform(device, "1.1.0");
        process();

        assertThat(row(u)).containsEntry("state", "NOTIFIED");
        assertThat(row(failed)).containsEntry("state", "FAILED");
        Map<String, Object> fw = firmware(device);
        assertThat(fw).containsEntry("firmware_version", "1.1.0");
        assertThat(fw.get("firmware_changed_at")).isNotNull();
    }

    @Test
    void sameVersionInformDoesNotWrite() {
        Instant changedAt = Instant.parse("2026-01-01T00:00:00Z");
        setFirmware(device, "1.0.0", changedAt);

        inform(device, "1.0.0");
        inform(device, "1.0.0");
        process();

        Map<String, Object> fw = firmware(device);
        assertThat(fw).containsEntry("firmware_version", "1.0.0");
        assertThat(((Timestamp) fw.get("firmware_changed_at")).toInstant()).isEqualTo(changedAt);
        assertThat(pendingCount()).isZero();
    }

    @Test
    void informBatchUsesTwoStatementsPerTenant() {
        if (!counterRegistered) {
            sqlSessionFactory.getConfiguration().addInterceptor(StatementCounter.INSTANCE);
            counterRegistered = true;
        }
        long otherTenant = createTenant("ota");
        List<TestDevice> devices = new ArrayList<>();
        List<String> upgrades = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            devices.add(createDevice(defaultTenantId(), "ENABLED"));
            devices.add(createDevice(otherTenant, "ENABLED"));
        }
        for (int i = 0; i < devices.size(); i++) {
            TestDevice d = devices.get(i);
            if (i % 3 == 0) {
                upgrades.add(upgrade(d, i % 2 == 0 ? "NOTIFIED" : "IN_PROGRESS", "2.0.0"));
            }
            if (i % 5 == 0) {
                setFirmware(d, "2.0.0", Instant.parse("2026-01-01T00:00:00Z"));
            }
        }
        for (TestDevice d : devices) {
            inform(d, "2.0.0");
        }
        // 同一设备批内多条：取最后一条
        inform(devices.get(1), "1.9.0");
        inform(devices.get(1), "2.0.0");

        StatementCounter.INSTANCE.count.set(0);
        StatementCounter.INSTANCE.watched = Thread.currentThread();
        int read = runner.pollOnce();
        StatementCounter.INSTANCE.watched = null;

        assertThat(read).isEqualTo(devices.size() + 2);
        assertThat(StatementCounter.INSTANCE.count.get()).isEqualTo(2 * 2);
        for (TestDevice d : devices) {
            assertThat(firmware(d)).containsEntry("firmware_version", "2.0.0");
        }
        for (String u : upgrades) {
            assertThat(row(u)).as(u).containsEntry("state", "SUCCEEDED");
        }
        assertThat(((Timestamp) firmware(devices.get(0)).get("firmware_changed_at")).toInstant())
                .isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
        assertThat(pendingCount()).isZero();
    }

    @Test
    void forgedIdFromOtherDeviceIsUnknownUpgrade() {
        String u = upgrade(device, "NOTIFIED", "1.2.0");
        TestDevice other = createDevice(defaultTenantId(), "ENABLED");

        String forged = progress(other, u, "DOWNLOADING", 50);
        String missing = progress(device, "u-NOSUCH", "DOWNLOADING", 50);
        process();

        assertThat(deadReason(forged)).contains("UNKNOWN_UPGRADE");
        assertThat(deadReason(missing)).contains("UNKNOWN_UPGRADE");
        assertThat(row(u)).containsEntry("state", "NOTIFIED");
        assertThat(pendingCount()).isZero();
    }

    @Test
    void invalidOtaIsDeadLettered() {
        String u = upgrade(device, "NOTIFIED", "1.2.0");

        String unknownMethod = publish(device, "{\"method\":\"reboot\"}");
        String failedZero = publish(device, "{\"method\":\"progress\",\"id\":\"" + u + "\",\"step\":\"FAILED\",\"code\":0}");
        String badVersion = inform(device, "1.2.0 beta");
        String badPercent = progress(device, u, "DOWNLOADING", 101);
        process();

        assertThat(deadReason(unknownMethod)).contains("INVALID_OTA");
        assertThat(deadReason(failedZero)).contains("INVALID_OTA");
        assertThat(deadReason(badVersion)).contains("INVALID_OTA");
        assertThat(deadReason(badPercent)).contains("INVALID_OTA");
        assertThat(row(u)).containsEntry("state", "NOTIFIED");
        assertThat(firmware(device).get("firmware_version")).isNull();
        assertThat(pendingCount()).isZero();
    }

    @Test
    void postgresDownLeavesOtaUnacked() {
        String u = upgrade(device, "NOTIFIED", "1.2.0");
        Object realProgress = ReflectionTestUtils.getField(processor, "otaProgress");
        Object realInforms = ReflectionTestUtils.getField(processor, "otaInforms");
        OtaProgressHandler progressDown = mock(OtaProgressHandler.class);
        when(progressDown.apply(anyLong(), anyString(), any()))
                .thenThrow(new CannotGetJdbcConnectionException("connection refused"));
        OtaInformHandler informDown = mock(OtaInformHandler.class);
        doThrow(new CannotGetJdbcConnectionException("connection refused")).when(informDown).applyAll(anyList());
        String p;
        String i;
        ReflectionTestUtils.setField(processor, "otaProgress", progressDown);
        ReflectionTestUtils.setField(processor, "otaInforms", informDown);
        try {
            p = progress(device, u, "DOWNLOADING", 40);
            i = inform(device, "1.2.0");
            process();

            // 可恢复错误：不 ACK、不进死信、不原地重试
            assertThat(pendingCount()).isEqualTo(2);
            assertThat(deadReason(p)).isEmpty();
            assertThat(deadReason(i)).isEmpty();
            assertThat(row(u)).containsEntry("state", "NOTIFIED");
        } finally {
            ReflectionTestUtils.setField(processor, "otaProgress", realProgress);
            ReflectionTestUtils.setField(processor, "otaInforms", realInforms);
        }

        // 数据库恢复后由认领重投处理：进度在逐条循环中、inform 在其后按批
        drain();
        Map<String, Object> r = row(u);
        assertThat(r).containsEntry("state", "SUCCEEDED").containsEntry("step", "DOWNLOADING");
        assertThat(firmware(device)).containsEntry("firmware_version", "1.2.0");
        assertThat(deadReason(p)).isEmpty();
        assertThat(deadReason(i)).isEmpty();
        assertThat(pendingCount()).isZero();
    }
}
