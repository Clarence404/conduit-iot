package dev.conduit.server.batch;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.command.CommandDtos.IssueCommandRequest;
import dev.conduit.server.command.CommandReplyParser.Reply;
import dev.conduit.server.command.CommandService;
import dev.conduit.server.command.IssueOutcome;
import dev.conduit.server.shadow.ShadowDtos.ShadowBatchOutcome;
import dev.conduit.server.shadow.ShadowService;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.BatchJobClaimMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 执行器的租约、续跑与防重复（V0.4-A3 spec 5.1、5.3、9）。本类不打开 Spring 中的执行器（测试配置默认关闭），
 * 而是手动构造多个 {@link BatchJobRunner}（不同 owner）并逐步驱动 {@code pollOnce} / {@code roundOnce}，
 * 以确定的步骤模拟「两个实例并发」「执行者宕机」「认领后、调用前宕机」「调用后、回写前宕机」。
 * <p>宕机的模拟：停止驱动该执行者，并把租约改为已过期（相当于 30 秒没有心跳）；「回写前宕机」用真实的 A1 / A2 批量入口
 * 建出指令 / 期望值，再把设备记录置为「RUNNING 无 ref_id、started_at 在 2 分钟前」。
 * <p>本类缩短时间参数（租约 4 秒、心跳 1 秒、stale-claim 5 秒、poll 500 毫秒；stale-claim 必须长于租约）：失去租约的执行者
 * 留下的「RUNNING 无 ref_id」记录由新持有者经补回续上，测试不必等满 60 秒。手动构造的执行者使用同一份配置。
 * <p>共享数据库中可能有其他测试类留下的任务，执行者也会认领它们；断言只针对本测试的任务。
 */
@SpringBootTest(properties = {
        "conduit.batch.lease=4s",
        "conduit.batch.heartbeat=1s",
        "conduit.batch.stale-claim=5s",
        "conduit.batch.poll=500ms"})
class BatchJobRunnerIT extends BatchExecutionSupport {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    BatchJobClaimMapper claims;

    @Autowired
    BatchJobRound round;

    @Autowired
    BatchRetentionCleaner retention;

    @Autowired
    CommandService commandService;

    @Autowired
    ShadowService shadowService;

    @Autowired
    dev.conduit.server.credential.CredentialRotationService rotationService;

    @Autowired
    dev.conduit.server.ota.OtaUpgradeService upgradeService;

    @Autowired
    dev.conduit.server.ota.OtaPackageService packageService;

    @Autowired
    Clock clock;

    @Autowired
    BatchProperties props;

    @Autowired
    BatchJobMapper jobMapper;

    @Autowired
    BatchJobItemMapper itemMapper;

    @Autowired
    dev.conduit.server.device.DeviceMapper deviceMapper;

    @Autowired
    BatchRunIdentity identity;

    @Autowired
    BatchResultTracker tracker;

    @Autowired
    BatchRecovery recovery;

    @Autowired
    org.springframework.transaction.support.TransactionTemplate tx;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenant();
    }

    private BatchJobRunner runner(String name) {
        return runner(name, round, props);
    }

    private BatchJobRunner runner(String name, BatchJobRound r, BatchProperties p) {
        return new BatchJobRunner(claims, r, retention, p, clock, name + "-" + unique(""));
    }

    /** 与 Spring 中的轮次相同，只是 A1 / A2 换成给定实例（用于让某个执行者的调用停住）。 */
    private BatchJobRound roundWith(CommandService commands, ShadowService shadows) {
        return new BatchJobRound(jobMapper, itemMapper, deviceMapper, commands, shadows, rotationService, upgradeService,
                packageService, presence, identity, tracker, recovery, tx, clock, props);
    }

    /** 反复认领直到持有给定任务（共享库里可能有更早的任务排在前面）。 */
    private void claimUntilHeld(BatchJobRunner r, long id) {
        waitUntil("claimed by " + r.owner(), Duration.ofSeconds(20), () -> {
            r.pollOnce();
            return r.heldIds().contains(id);
        });
    }

    /** 驱动执行者：每 50 毫秒认领一次、执行一轮，直到条件成立。 */
    private void drive(BatchJobRunner r, String what, Supplier<Boolean> until) {
        waitUntil(what, Duration.ofSeconds(40), () -> {
            r.pollOnce();
            r.heartbeatOnce();
            r.roundOnce();
            return until.get();
        });
    }

    private void expireLease(long id) {
        jdbc.update("update batch_job set lease_until = now() - interval '1 second' where id = ?", id);
    }

    private AuthPrincipal adminPrincipal() {
        return new AuthPrincipal(userId(adminName), tenant, adminName, Roles.TENANT_ADMIN);
    }

    /** 把第 seq 台设备置为「已认领、未回写」：RUNNING、无 ref_id、started_at 在 2 分钟前，并同步计数。 */
    private void strandItem(long id, int seq) {
        int n = jdbc.update("update batch_job_item set state = 'RUNNING', attempts = 1, "
                + "started_at = now() - interval '2 minutes' where job_id = ? and seq = ? and state = 'PENDING'", id, seq);
        assertThat(n).isEqualTo(1);
        jdbc.update("update batch_job set pending_count = pending_count - 1, running_count = running_count + 1 where id = ?",
                id);
    }

    @Test
    void twoRunnersSameJobExecuteEachDeviceOnce() throws Exception {
        List<String> keys = devices(30, "d", true);
        sim.reply(keys, 0);
        long id = invokeJob("\"rate\":100");
        BatchJobRunner a = runner("a");
        BatchJobRunner b = runner("b");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            AtomicBoolean expired = new AtomicBoolean();
            // 执行到一半时让租约过期一次：持有者在下一次写入时发现失去租约，另一个执行者接手
            Runnable expireHalfway = () -> {
                if (count(id, "pending_count") < 20 && expired.compareAndSet(false, true)) {
                    expireLease(id);
                }
            };
            List<CompletableFuture<Void>> loops = List.of(a, b).stream().map(r -> CompletableFuture.runAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
                while (System.nanoTime() < deadline && !"COMPLETED".equals(state(id))) {
                    r.pollOnce();
                    r.heartbeatOnce();
                    r.roundOnce();
                    expireHalfway.run();
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }, pool)).toList();
            start.countDown();
            CompletableFuture.allOf(loops.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(state(id)).isEqualTo("COMPLETED");
        assertThat(count(id, "succeeded_count")).isEqualTo(30);
        for (String k : keys) {
            assertThat(commandsFor(id, k)).as(k).isEqualTo(1);
        }
        assertCountsConsistent(id);
    }

    @Test
    void leaseExpiryHandsOver() throws Exception {
        List<String> keys = devices(6, "d", true);
        sim.reply(keys, 0);
        long id = invokeJob("\"rate\":2");
        BatchJobRunner a = runner("a");
        claimUntilHeld(a, id);
        a.roundOnce();
        assertThat(commandsOf(id)).isBetween(1, 2);

        // a 宕机：不再驱动，租约到期
        expireLease(id);
        BatchJobRunner b = runner("b");
        claimUntilHeld(b, id);
        assertThat(job(id).get("lease_owner")).isEqualTo(b.owner());
        // a 醒来后的一轮不会再写任何东西
        int before = commandsOf(id);
        a.roundOnce();
        assertThat(a.heldIds()).doesNotContain(id);
        assertThat(commandsOf(id)).isEqualTo(before);

        drive(b, "completed by b", () -> "COMPLETED".equals(state(id)));
        for (String k : keys) {
            assertThat(commandsFor(id, k)).as(k).isEqualTo(1);
        }
        assertCountsConsistent(id);
    }

    @Test
    void crashAfterClaimBeforeCallRedoesOnce() throws Exception {
        List<String> keys = devices(3, "d", true);
        sim.reply(keys, 0);
        long id = invokeJob(null);
        strandItem(id, 1);
        assertCountsConsistent(id);

        BatchJobRunner r = runner("r");
        drive(r, "completed", () -> "COMPLETED".equals(state(id)));
        Map<String, Object> redone = item(id, keys.get(0));
        assertThat(redone.get("state")).isEqualTo("SUCCEEDED");
        assertThat(((Number) redone.get("attempts")).intValue()).isEqualTo(2);
        for (String k : keys) {
            assertThat(commandsFor(id, k)).as(k).isEqualTo(1);
        }
        assertCountsConsistent(id);
    }

    @Test
    void crashAfterCallBeforeRefRecoversRef() throws Exception {
        // INVOKE_SERVICE：指令已建（带 batch_job_id），设备记录还没有 ref_id
        List<String> keys = devices(2, "i", true);
        sim.reply(keys, 0);
        long invoke = invokeJob(null);
        strandItem(invoke, 1);
        var params = JSON.readTree("{\"open\":true}");
        IssueOutcome issued = TenantContext.callAs(tenant, () -> commandService.issueForBatch(
                new BatchContext(invoke, adminPrincipal()), keys.get(0), new IssueCommandRequest("setValve", params)));
        assertThat(issued.kind()).isEqualTo(IssueOutcome.Kind.ISSUED);

        BatchJobRunner r = runner("r");
        drive(r, "invoke completed", () -> "COMPLETED".equals(state(invoke)));
        assertThat(item(invoke, keys.get(0)).get("ref_id")).isEqualTo(issued.commandId());
        assertThat(item(invoke, keys.get(0)).get("state")).isEqualTo("SUCCEEDED");
        assertThat(commandsFor(invoke, keys.get(0))).isEqualTo(1);
        assertCountsConsistent(invoke);

        // SET_DESIRED：期望值已写入（条目带本任务 batchJobId），设备记录还没有 ref_id
        long otherSite = newSite("补回测试站");
        String dk = device(otherSite, "s-1");
        online(dk);
        long desired = ((Number) com.jayway.jsonpath.JsonPath.read(createAt(admin, otherSite, "SET_DESIRED",
                "{\"desired\":{\"powerLimit\":80}}", null).andReturn().getResponse()
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8), "$.id")).longValue();
        strandItem(desired, 1);
        sim.silent.add(dk); // 先不确认，确保补回的是写入时的版本
        var patch = JSON.readTree("{\"powerLimit\":80}");
        ShadowBatchOutcome written = TenantContext.callAs(tenant, () -> shadowService.patchDesiredForBatch(
                new BatchContext(desired, adminPrincipal()), dk, patch));
        long version = written.version();

        drive(r, "ref recovered", () -> item(desired, dk).get("ref_id") != null);
        assertThat(item(desired, dk).get("ref_id")).isEqualTo(Long.toString(version));
        sim.silent.remove(dk);
        drive(r, "desired completed", () -> "COMPLETED".equals(state(desired)) && count(desired, "running_count") == 0);
        assertThat(item(desired, dk).get("state")).isEqualTo("SUCCEEDED");
        // 没有第二次写入
        assertThat(jdbc.queryForObject("select version from device_shadow where device_id = ?", Long.class, deviceId(dk)))
                .isEqualTo(version);
        assertCountsConsistent(desired);

        // ROTATE_SECRET：轮换已建（带本任务 batch_job_id），设备记录还没有 ref_id
        long rotSite = newSite("轮换补回站");
        String rk = rotDevices(rotSite, 1, "rot", true).getFirst();
        long rotate = ((Number) com.jayway.jsonpath.JsonPath.read(createAt(admin, rotSite, "ROTATE_SECRET", "{}", null)
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8), "$.id")).longValue();
        strandItem(rotate, 1);
        sim.rotSilent.add(rk); // 先不确认，确保补回的是发起时的轮换
        var issuedRotation = TenantContext.callAs(tenant, () -> rotationService.issueForBatch(
                new BatchContext(rotate, adminPrincipal()), rk,
                java.time.Instant.now().plus(java.time.Duration.ofHours(1))));
        assertThat(issuedRotation.kind()).isEqualTo(dev.conduit.server.credential.RotationOutcome.Kind.ISSUED);

        drive(r, "rotation ref recovered", () -> item(rotate, rk).get("ref_id") != null);
        assertThat(item(rotate, rk).get("ref_id")).isEqualTo(issuedRotation.rotationId());
        sim.rotSilent.remove(rk);
        drive(r, "rotate completed", () -> "COMPLETED".equals(state(rotate)) && count(rotate, "running_count") == 0);
        assertThat(item(rotate, rk).get("state")).isEqualTo("SUCCEEDED");
        // 没有第二次发起
        assertThat(rotationsOf(rotate)).hasSize(1);
        assertCountsConsistent(rotate);

        // UPGRADE_FIRMWARE：升级已建（带本任务 batch_job_id），设备记录还没有 ref_id
        long upSite = newSite("升级补回站");
        String uk = device(upSite, "up-1");
        online(uk);
        long pkg = otaPackage("9.9.9");
        long upgrade = ((Number) com.jayway.jsonpath.JsonPath.read(createAt(admin, upSite, "UPGRADE_FIRMWARE",
                        "{\"packageId\":" + pkg + "}", null)
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isCreated())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8), "$.id")).longValue();
        strandItem(upgrade, 1);
        var issuedUpgrade = TenantContext.callAs(tenant, () -> upgradeService.issueForBatch(
                new BatchContext(upgrade, adminPrincipal()), uk, pkg, 60,
                java.time.Instant.now().plus(java.time.Duration.ofHours(1))));
        assertThat(issuedUpgrade.kind()).isEqualTo(dev.conduit.server.ota.UpgradeOutcome.Kind.ISSUED);

        drive(r, "upgrade ref recovered", () -> item(upgrade, uk).get("ref_id") != null);
        assertThat(item(upgrade, uk).get("ref_id")).isEqualTo(issuedUpgrade.upgradeId());
        sim.ota.add(uk); // 补回之后才让设备响应，确保补回的是发起时的升级
        drive(r, "upgrade completed", () -> "COMPLETED".equals(state(upgrade)) && count(upgrade, "running_count") == 0);
        assertThat(item(upgrade, uk).get("state")).isEqualTo("SUCCEEDED");
        // 没有第二次发起
        assertThat(upgradesOf(upgrade)).hasSize(1);
        assertCountsConsistent(upgrade);
    }

    @Test
    void twoRunnersUpgradeEachDeviceOnce() throws Exception {
        List<String> keys = devices(20, "u", true);
        sim.ota.addAll(keys);
        long id = createJob(admin, "UPGRADE_FIRMWARE", "{\"packageId\":" + otaPackage("2.0.0") + "}", "\"rate\":100");
        BatchJobRunner a = runner("a");
        BatchJobRunner b = runner("b");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            AtomicBoolean expired = new AtomicBoolean();
            // 执行到一半时让租约过期一次：持有者在下一次写入时发现失去租约，另一个执行者接手
            Runnable expireHalfway = () -> {
                if (count(id, "pending_count") < 12 && expired.compareAndSet(false, true)) {
                    expireLease(id);
                }
            };
            List<CompletableFuture<Void>> loops = List.of(a, b).stream().map(r -> CompletableFuture.runAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
                while (System.nanoTime() < deadline && !"COMPLETED".equals(state(id))) {
                    r.pollOnce();
                    r.heartbeatOnce();
                    r.roundOnce();
                    expireHalfway.run();
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }, pool)).toList();
            start.countDown();
            CompletableFuture.allOf(loops.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(state(id)).isEqualTo("COMPLETED");
        assertThat(count(id, "succeeded_count")).isEqualTo(20);
        // 每台设备恰好一次发起
        for (String k : keys) {
            assertThat(upgradesOf(id).stream().filter(x -> k.equals(x.get("device_key"))).count()).as(k).isEqualTo(1);
        }
        assertCountsConsistent(id);
    }

    @Test
    void twoRunnersRotateEachDeviceOnce() throws Exception {
        List<String> keys = rotDevices(20, "r", true);
        long id = createJob(admin, "ROTATE_SECRET", "{}", "\"rate\":100");
        BatchJobRunner a = runner("a");
        BatchJobRunner b = runner("b");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            AtomicBoolean expired = new AtomicBoolean();
            // 执行到一半时让租约过期一次：持有者在下一次写入时发现失去租约，另一个执行者接手
            Runnable expireHalfway = () -> {
                if (count(id, "pending_count") < 12 && expired.compareAndSet(false, true)) {
                    expireLease(id);
                }
            };
            List<CompletableFuture<Void>> loops = List.of(a, b).stream().map(r -> CompletableFuture.runAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
                while (System.nanoTime() < deadline && !"COMPLETED".equals(state(id))) {
                    r.pollOnce();
                    r.heartbeatOnce();
                    r.roundOnce();
                    expireHalfway.run();
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }, pool)).toList();
            start.countDown();
            CompletableFuture.allOf(loops.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(state(id)).isEqualTo("COMPLETED");
        assertThat(count(id, "succeeded_count")).isEqualTo(20);
        // 每台设备恰好一次发起
        for (String k : keys) {
            assertThat(rotationsOf(id).stream().filter(x -> k.equals(x.get("device_key"))).count()).as(k).isEqualTo(1);
        }
        assertCountsConsistent(id);
    }

    @Test
    void terminalJobStillTrackedUntilWindow() throws Exception {
        List<String> keys = devices(3, "d", true); // 先不回执
        long id = invokeJob("\"rate\":100");
        BatchJobRunner a = runner("a");
        drive(a, "all issued", () -> count(id, "pending_count") == 0 && commandsOf(id) == 3);

        control(admin, id, "cancel");
        assertThat(state(id)).isEqualTo("CANCELLED");
        // a 宕机；b 认领仍有 RUNNING 设备的终态任务
        expireLease(id);
        BatchJobRunner b = runner("b");
        claimUntilHeld(b, id);

        // 指令超时（A1 清扫的暂定终态）→ UNKNOWN；之后晚到的回执改写为 SUCCEEDED，计数随之调整
        String first = (String) item(id, keys.get(0)).get("ref_id");
        jdbc.update("update device_command set status = 'TIMED_OUT', finished_at = now() where id = ?", first);
        drive(b, "first unknown", () -> "UNKNOWN".equals(item(id, keys.get(0)).get("state")));
        assertThat(item(id, keys.get(0)).get("reason")).isEqualTo("TIMED_OUT");
        assertCountsConsistent(id);

        commandUpdater.applyReply(tenant, keys.get(0), new Reply(first, 0, null, null));
        sim.reply(keys.subList(1, 3), 0);
        drive(b, "all succeeded", () -> count(id, "succeeded_count") == 3);
        assertThat(count(id, "unknown_count")).isZero();
        assertThat(state(id)).isEqualTo("CANCELLED");
        assertCountsConsistent(id);

        // 已没有需要推进的设备：释放租约，之后不再被认领
        drive(b, "released", () -> job(id).get("lease_owner") == null);
        b.pollOnce();
        assertThat(b.heldIds()).doesNotContain(id);
        assertThat(job(id).get("lease_owner")).isNull();
    }

    @Test
    void cancelAfterLeaseExpiryStopsStaleExecutor() throws Exception {
        List<String> keys = devices(6, "d", true);
        long id = invokeJob("\"rate\":2");
        BatchJobRunner a = runner("a");
        claimUntilHeld(a, id);
        a.roundOnce();
        int issued = commandsOf(id);
        assertThat(issued).isPositive();

        // a 失联、租约过期：接口直接收尾取消
        expireLease(id);
        control(admin, id, "cancel");
        assertThat(count(id, "pending_count")).isZero();
        // a 醒来：不能再认领或下发
        a.roundOnce();
        a.roundOnce();
        assertThat(commandsOf(id)).isEqualTo(issued);
        assertThat(a.heldIds()).doesNotContain(id);
        assertThat(keys).hasSize(6);
        assertCountsConsistent(id);
    }

    @Test
    void retentionDeletesOldTerminalJobs() {
        devices(2, "d", false);
        long old = insertJob("INVOKE_SERVICE", "{\"service\":\"setValve\",\"params\":{\"open\":true}}", userId(adminName));
        long recent = insertJob("INVOKE_SERVICE", "{\"service\":\"setValve\",\"params\":{\"open\":true}}", userId(adminName));
        long active = insertJob("INVOKE_SERVICE", "{\"service\":\"setValve\",\"params\":{\"open\":true}}", userId(adminName));
        jdbc.update("update batch_job set state = 'COMPLETED', finished_at = now() - interval '91 days' where id = ?", old);
        jdbc.update("update batch_job set state = 'COMPLETED', finished_at = now() - interval '89 days' where id = ?", recent);

        assertThat(retention.purge(Instant.now())).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from batch_job where id = ?", Integer.class, old)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from batch_job_item where job_id = ?", Integer.class, old)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from batch_job where id in (?, ?)", Integer.class, recent, active))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from batch_job_item where job_id = ?", Integer.class, recent))
                .isEqualTo(2);
    }

    /**
     * 让执行者 A 的 A1 / A2 调用停住：A 认领了设备、进入调用后停顿（如 GC 或虚拟机暂停），租约过期，B 接手；B 在
     * stale-claim 之后查不到已执行的证据，把设备置回 PENDING 重做。A 醒来后它的调用必须被租约栅栏拦下。
     *
     * @return 停住的执行者与放行它的闩、它所在的线程结果
     */
    private Stalled stallFirstCall(BatchJobType type, long jobId) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        org.mockito.stubbing.Answer<Object> stall = inv -> {
            entered.countDown();
            assertThat(release.await(90, TimeUnit.SECONDS)).isTrue();
            return inv.callRealMethod();
        };
        CommandService commands = commandService;
        ShadowService shadows = shadowService;
        if (type == BatchJobType.INVOKE_SERVICE) {
            commands = org.mockito.Mockito.spy(commandService);
            org.mockito.Mockito.doAnswer(stall).when(commands).issueForBatch(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any());
        } else {
            shadows = org.mockito.Mockito.spy(shadowService);
            org.mockito.Mockito.doAnswer(stall).when(shadows).patchDesiredForBatch(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any());
        }
        BatchJobRunner a = runner("a", roundWith(commands, shadows), props);
        claimUntilHeld(a, jobId);
        CompletableFuture<Integer> aRound = CompletableFuture.supplyAsync(a::roundOnce);
        assertThat(entered.await(20, TimeUnit.SECONDS)).as("A entered its call").isTrue();
        return new Stalled(a, release, aRound);
    }

    private record Stalled(BatchJobRunner runner, CountDownLatch release, CompletableFuture<Integer> round) {
    }

    @Test
    void stalledInvokeCallIsFencedAfterTakeover() throws Exception {
        List<String> keys = devices(1, "d", true);
        sim.reply(keys, 0);
        long id = invokeJob(null);
        Stalled a = stallFirstCall(BatchJobType.INVOKE_SERVICE, id);
        assertThat(item(id, keys.get(0)).get("state")).isEqualTo("RUNNING");

        // A 停顿期间租约过期，B 接手；超过 stale-claim 后补回查不到指令，置回 PENDING 并重做
        expireLease(id);
        BatchJobRunner b = runner("b");
        drive(b, "completed by b", () -> "COMPLETED".equals(state(id)));
        assertThat(commandsFor(id, keys.get(0))).isEqualTo(1);

        // A 醒来：它的调用被租约栅栏拦下，不建第二条指令
        a.release().countDown();
        a.round().get(30, TimeUnit.SECONDS);
        assertThat(a.runner().heldIds()).doesNotContain(id);
        assertThat(commandsFor(id, keys.get(0))).isEqualTo(1);
        Map<String, Object> it = item(id, keys.get(0));
        assertThat(it.get("state")).isEqualTo("SUCCEEDED");
        assertThat(((Number) it.get("attempts")).intValue()).isEqualTo(2);
        assertCountsConsistent(id);
    }

    @Test
    void stalledDesiredCallIsFencedAfterTakeover() throws Exception {
        List<String> keys = devices(1, "d", true);
        String dk = keys.get(0);
        long id = desiredJob(80, null);
        Stalled a = stallFirstCall(BatchJobType.SET_DESIRED, id);

        expireLease(id);
        BatchJobRunner b = runner("b");
        drive(b, "completed by b", () -> "COMPLETED".equals(state(id)) && count(id, "running_count") == 0);

        a.release().countDown();
        a.round().get(30, TimeUnit.SECONDS);
        assertThat(a.runner().heldIds()).doesNotContain(id);
        // 期望值只被本任务写过一次：影子版本只增加 1，条目带本任务 id
        Map<String, Object> shadow = jdbc.queryForMap(
                "select version, desired::text as desired from device_shadow where device_id = ?", deviceId(dk));
        assertThat(((Number) shadow.get("version")).longValue()).isEqualTo(1);
        assertThat((String) shadow.get("desired")).contains("\"batchJobId\": " + id);
        assertThat(item(id, dk).get("state")).isEqualTo("SUCCEEDED");
        assertThat(item(id, dk).get("ref_id")).isEqualTo("1");
        assertCountsConsistent(id);
    }

    @Test
    void trackingJobsDoNotBlockActiveClaims() throws Exception {
        devices(1, "d", true);
        long run = userId(adminName);
        // 暂时挂起共享库中其他租户可被认领的任务，让认领结果只取决于本测试的任务
        jdbc.update("update batch_job set lease_owner = 'parked-by-test', lease_until = now() + interval '1 hour' "
                + "where tenant_id <> ? and (lease_until is null or lease_until < now())", tenant);
        try {
            List<Long> tracking = new java.util.ArrayList<>();
            for (int i = 0; i < 55; i++) {
                long t = insertJob("INVOKE_SERVICE", "{\"service\":\"setValve\",\"params\":{\"open\":true}}", run);
                // 已取消、设备仍在等结果：只需跟踪
                jdbc.update("update batch_job_item set state = 'RUNNING', attempts = 1, started_at = now() where job_id = ?", t);
                jdbc.update("update batch_job set state = 'CANCELLED', finished_at = now(), pending_count = 0, "
                        + "running_count = total where id = ?", t);
                tracking.add(t);
            }
            BatchProperties d = props;
            BatchProperties small = new BatchProperties(d.maxTargets(), d.maxActivePerTenant(), d.executor(), d.poll(),
                    20, 1, 60, d.lease(), d.heartbeat(), d.tick(), d.resultBatch(), d.retryOffline(), d.staleClaim(),
                    d.maxRatePerTenant(), d.trackingGrace(), d.retention());
            BatchJobRunner r = runner("caps", round, small);
            waitUntil("tracking jobs held", Duration.ofSeconds(20), () -> {
                r.pollOnce();
                return r.heldIds().containsAll(tracking);
            });
            assertThat(r.heldIds()).hasSizeGreaterThanOrEqualTo(55);

            // 55 个跟踪任务（多于活跃上限 1）不挡住新的 RUNNING 任务；活跃上限仍然生效
            long first = insertJob("INVOKE_SERVICE", "{\"service\":\"setValve\",\"params\":{\"open\":true}}", run);
            long second = insertJob("INVOKE_SERVICE", "{\"service\":\"setValve\",\"params\":{\"open\":true}}", run);
            r.pollOnce();
            r.pollOnce();
            assertThat(r.heldIds()).contains(first).doesNotContain(second);
            assertThat(job(second).get("lease_owner")).isNull();
        } finally {
            jdbc.update("update batch_job set lease_owner = null, lease_until = null where lease_owner = 'parked-by-test'");
        }
    }
}
