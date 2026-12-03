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
 * <p>本类把 {@code stale-claim} 设为 3 秒（默认 60 秒）：失去租约的执行者在调用之后回写失败，留下「RUNNING 无 ref_id」的记录，
 * 由新持有者经补回续上；缩短后测试不必等满 60 秒。
 * <p>共享数据库中可能有其他测试类留下的任务，执行者也会认领它们；断言只针对本测试的任务。
 */
@SpringBootTest(properties = "conduit.batch.stale-claim=3s")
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
    Clock clock;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenant();
    }

    private BatchJobRunner runner(String name) {
        return new BatchJobRunner(claims, round, retention, BatchProperties.defaults(), clock, name + "-" + unique(""));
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
}
