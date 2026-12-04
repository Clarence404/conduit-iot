package dev.conduit.server.batch;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.credential.CredentialRotationService;
import dev.conduit.server.credential.CredentialRotationSweeper;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.ota.OtaUpgradeSweeper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.annotation.DirtiesContext;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批量任务执行器端到端（shadow 授权模式，V0.4-A3 spec 4、5、7）：真实 PostgreSQL + Redis，执行器在后台线程中运行
 * （本类显式打开 {@code conduit.batch.executor.enabled}，并缩短认领、轮次、心跳与离线重试间隔），
 * 设备由 {@link DeviceSim} 经真实 A1 / A2 状态改写路径回执 / 确认，轮换与固件升级经上行总线确认 / 上报。
 * <p>每个场景结束都断言任务计数与设备记录一致（{@link #assertCountsConsistent}）。
 * <p>{@code @DirtiesContext}：本类的上下文带着运行中的执行器，测试结束即关闭，不能被后续测试类复用（它们断言任务保持 RUNNING / PENDING）。
 */
@SpringBootTest(properties = {
        "conduit.batch.executor.enabled=true",
        "conduit.batch.poll=200ms",
        "conduit.batch.tick=200ms",
        "conduit.batch.heartbeat=1s",
        "conduit.batch.lease=5s",
        "conduit.batch.retry-offline=1s"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class BatchJobExecutionIT extends BatchExecutionSupport {

    @Autowired
    CredentialRotationService rotationService;

    @Autowired
    CredentialRotationSweeper sweeper;

    @Autowired
    OtaUpgradeSweeper otaSweeper;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenant();
    }

    @Test
    void invokeServiceHappyPath() throws Exception {
        List<String> keys = devices(20, "d", true);
        sim.reply(keys, 0);
        long id = invokeJob("\"rate\":100");

        waitUntil("job completed", () -> "COMPLETED".equals(state(id)));
        assertThat(count(id, "succeeded_count")).isEqualTo(20);
        assertThat(job(id).get("finished_at")).isNotNull();
        for (String k : keys) {
            assertThat(commandsFor(id, k)).as(k).isEqualTo(1);
            Map<String, Object> it = item(id, k);
            assertThat(it.get("state")).isEqualTo("SUCCEEDED");
            assertThat((String) it.get("ref_id")).startsWith("c-");
        }
        assertThat(jdbc.queryForList("select distinct created_by_name from device_command where batch_job_id = ?",
                String.class, id)).containsExactly(adminName + "（批量 #" + id + "）");
        assertCountsConsistent(id);
        // 已没有需要推进的设备：释放租约
        waitUntil("lease released", () -> job(id).get("lease_owner") == null);
    }

    @Test
    void offlineRetriesUntilOnline() throws Exception {
        List<String> keys = devices(3, "d", true);
        String late = keys.get(1);
        offline(late);
        sim.reply(keys, 0);
        long id = invokeJob(null);

        waitUntil("online devices done", () -> items(id, "SUCCEEDED") == 2);
        Map<String, Object> waiting = item(id, late);
        assertThat(waiting.get("state")).isEqualTo("PENDING");
        assertThat(waiting.get("reason")).isEqualTo("DEVICE_OFFLINE");
        assertThat(waiting.get("next_attempt_at")).isNotNull();
        assertThat(commandsFor(id, late)).isZero();
        assertThat(state(id)).isEqualTo("RUNNING");
        assertCountsConsistent(id);

        online(late);
        waitUntil("job completed", () -> "COMPLETED".equals(state(id)));
        assertThat(item(id, late).get("state")).isEqualTo("SUCCEEDED");
        // 离线检查只读在线状态、不认领（终审 C1）：只有上线后那一次真正的下发计入尝试次数
        assertThat(((Number) item(id, late).get("attempts")).intValue()).isEqualTo(1);
        assertThat(commandsFor(id, late)).isEqualTo(1);
        assertCountsConsistent(id);
    }

    /**
     * 终审 C1：执行顺序靠前的 200 台离线、靠后的 50 台在线，速率 5 台 / 秒（离线重试间隔本类为 1 秒）。
     * 离线检查只读在线状态、不耗令牌，且推后重试的排在从未尝试过的设备之后：在线的 50 台约 10 秒内全部下发，
     * 不会被离线重试占满令牌、拖到截止时间。旧实现中离线设备每次重试都占一个令牌且按 seq 排在前面，要 40 秒以上。
     */
    @Test
    void offlineRetriesDoNotStarveOnlineDevices() throws Exception {
        List<String> offline = devices(200, "a", false);
        List<String> online = devices(50, "b", true);
        sim.reply(online, 0);
        long started = System.nanoTime();
        long id = invokeJob("\"rate\":5");

        waitUntil("all online devices dispatched", Duration.ofSeconds(25), () -> jdbc.queryForObject(
                "select count(*) from device_command where batch_job_id = ? and device_key like ?", Integer.class,
                id, key("b-") + "%") == online.size());
        long seconds = Duration.ofNanos(System.nanoTime() - started).toSeconds();
        assertThat(seconds).as("online devices dispatched within").isLessThan(25);
        // 离线设备没有建任何指令、没有被认领（尝试次数 0），仍在等待重试
        assertThat(commandsOf(id)).isEqualTo(online.size());
        assertThat(jdbc.queryForObject("select count(*) from batch_job_item where job_id = ? and device_key like ? "
                + "and state = 'PENDING' and reason = 'DEVICE_OFFLINE' and attempts = 0", Integer.class, id,
                key("a-") + "%")).isEqualTo(offline.size());
        assertThat(state(id)).isEqualTo("RUNNING");
        waitUntil("online devices succeeded", () -> items(id, "SUCCEEDED") == online.size());
        assertCountsConsistent(id);

        // 离线设备上线后照常执行，每台只下发一次
        offline.subList(0, 5).forEach(this::online);
        sim.reply(offline.subList(0, 5), 0);
        waitUntil("first offline devices done after coming online", () -> items(id, "SUCCEEDED") == online.size() + 5);
        for (String k : offline.subList(0, 5)) {
            assertThat(commandsFor(id, k)).as(k).isEqualTo(1);
        }
        assertCountsConsistent(id);
    }

    @Test
    void offlineUntilDeadline() throws Exception {
        List<String> keys = devices(2, "d", true);
        offline(keys.get(1));
        sim.reply(keys, 0);
        long id = invokeJob(null);
        waitUntil("first done, second waiting", () -> items(id, "SUCCEEDED") == 1
                && "DEVICE_OFFLINE".equals(item(id, keys.get(1)).get("reason")));

        jdbc.update("update batch_job set deadline = now() - interval '1 second' where id = ?", id);
        waitUntil("job expired", () -> "EXPIRED".equals(state(id)));
        Map<String, Object> skipped = item(id, keys.get(1));
        assertThat(skipped.get("state")).isEqualTo("SKIPPED");
        assertThat(skipped.get("reason")).isEqualTo("OFFLINE_UNTIL_DEADLINE");
        assertThat(job(id).get("pause_reason")).isNull();
        assertCountsConsistent(id);
    }

    @Test
    void setDesiredWithAcks() throws Exception {
        List<String> keys = devices(10, "d", true);
        sim.rejectCode.put(keys.get(3), 3);
        sim.rejectCode.put(keys.get(7), 3);
        long id = desiredJob(80, "\"failureThreshold\":50");

        waitUntil("job completed and all acked", () -> "COMPLETED".equals(state(id))
                && count(id, "succeeded_count") + count(id, "failed_count") == 10);
        assertThat(count(id, "succeeded_count")).isEqualTo(8);
        assertThat(count(id, "failed_count")).isEqualTo(2);
        Map<String, Object> rejected = item(id, keys.get(3));
        assertThat(rejected.get("reason")).isEqualTo("REJECTED");
        assertThat((String) rejected.get("detail")).startsWith("code=3");
        // 影子条目带任务 id 与操作人标签，ref_id 为写入后的版本
        String desired = jdbc.queryForObject("select desired::text from device_shadow where device_id = ?", String.class,
                deviceId(keys.get(0)));
        assertThat(desired).contains("\"batchJobId\": " + id).contains("（批量 #" + id + "）");
        assertThat(item(id, keys.get(0)).get("ref_id")).isEqualTo(
                String.valueOf(jdbc.queryForObject("select version from device_shadow where device_id = ?", Long.class,
                        deviceId(keys.get(0)))));
        assertCountsConsistent(id);
    }

    @Test
    void offlineDevicesDoNotOccupyInFlight() throws Exception {
        List<String> keys = devices(150, "d", false);
        long id = desiredJob(80, "\"rate\":100,\"maxInFlight\":100");

        // 150 台都写入、等上线，不占在途名额：任务直接完成
        waitUntil("job completed", Duration.ofSeconds(60), () -> "COMPLETED".equals(state(id)));
        assertThat(count(id, "running_count")).isEqualTo(150);
        assertThat(jdbc.queryForObject("select count(*) from batch_job_item where job_id = ? and waiting_online",
                Integer.class, id)).isEqualTo(150);
        assertCountsConsistent(id);

        keys.forEach(this::online);
        waitUntil("all acked after coming online", Duration.ofSeconds(60), () -> count(id, "succeeded_count") == 150);
        assertThat(state(id)).isEqualTo("COMPLETED");
        assertCountsConsistent(id);
        waitUntil("lease released", () -> job(id).get("lease_owner") == null);
    }

    @Test
    void thresholdPausesAndResumeUsesNewBaseline() throws Exception {
        List<String> keys = devices(30, "d", true);
        sim.reply(keys, 2);
        long id = invokeJob("\"rate\":5,\"maxInFlight\":5");

        waitUntil("threshold pause", () -> "PAUSED".equals(state(id)));
        assertThat(job(id).get("pause_reason")).isEqualTo("THRESHOLD");
        assertThat(count(id, "failed_count")).isGreaterThanOrEqualTo(10);
        assertThat(count(id, "pending_count")).isPositive();
        waitUntil("in-flight drained", () -> count(id, "running_count") == 0);
        assertCountsConsistent(id);

        // 继续：之后的设备都成功。累计失败率仍远超 20 %，但阈值只看新结束的设备，不会立刻再停
        sim.reply(keys, 0);
        int failedAtResume = count(id, "failed_count");
        control(admin, id, "resume");
        assertThat(count(id, "threshold_base_failed")).isEqualTo(failedAtResume);
        waitUntil("job completed", Duration.ofSeconds(60), () -> "COMPLETED".equals(state(id)));
        assertThat(count(id, "failed_count")).isEqualTo(failedAtResume);
        assertThat(count(id, "succeeded_count")).isEqualTo(30 - failedAtResume);
        assertCountsConsistent(id);
    }

    @Test
    void canaryPausesThenContinues() throws Exception {
        List<String> keys = devices(20, "d", true);
        sim.reply(keys, 0);
        long id = invokeJob("\"canarySize\":5");

        waitUntil("canary pause", () -> "PAUSED".equals(state(id)));
        assertThat(job(id).get("pause_reason")).isEqualTo("CANARY");
        assertThat(count(id, "succeeded_count")).isEqualTo(5);
        assertThat(count(id, "pending_count")).isEqualTo(15);
        assertThat(commandsOf(id)).isEqualTo(5);
        assertCountsConsistent(id);

        control(admin, id, "resume");
        waitUntil("job completed", () -> "COMPLETED".equals(state(id)));
        assertThat(count(id, "succeeded_count")).isEqualTo(20);
        assertThat(commandsOf(id)).isEqualTo(20);
        assertCountsConsistent(id);
    }

    @Test
    void cancelStopsWithinOneRound() throws Exception {
        devices(20, "d", true); // 不回执：已下发的停在 RUNNING
        long id = invokeJob("\"rate\":2");
        waitUntil("some started", () -> count(id, "running_count") >= 2);

        control(admin, id, "cancel");
        waitUntil("pending finalized", Duration.ofSeconds(5), () -> count(id, "pending_count") == 0);
        assertThat(state(id)).isEqualTo("CANCELLED");
        int skipped = items(id, "SKIPPED");
        assertThat(skipped).isPositive();
        assertThat(jdbc.queryForList("select distinct reason from batch_job_item where job_id = ? and state = 'SKIPPED'",
                String.class, id)).containsExactly("CANCELLED");
        int issued = commandsOf(id);
        Thread.sleep(1500);
        assertThat(commandsOf(id)).isEqualTo(issued);
        // 已下发的设备不撤回，结果继续推进
        assertThat(count(id, "running_count")).isEqualTo(issued);
        assertCountsConsistent(id);
    }

    @Test
    void deviceDeletedMidJob() throws Exception {
        List<String> keys = devices(5, "d", true);
        String deletedRunning = keys.get(1);
        String deletedPending = keys.get(4);
        sim.reply(List.of(keys.get(0), keys.get(2), keys.get(3)), 0);
        long id = invokeJob("\"rate\":1");
        jdbc.update("delete from device where device_key = ?", deletedPending);

        waitUntil("second device issued", () -> item(id, deletedRunning).get("ref_id") != null);
        jdbc.update("delete from device where device_key = ?", deletedRunning);

        waitUntil("job completed", () -> "COMPLETED".equals(state(id)));
        for (String k : List.of(deletedRunning, deletedPending)) {
            Map<String, Object> it = item(id, k);
            assertThat(it.get("state")).as(k).isEqualTo("SKIPPED");
            assertThat(it.get("reason")).as(k).isEqualTo("DEVICE_DELETED");
            assertThat(it.get("device_id")).as(k).isNull();
        }
        assertThat(count(id, "succeeded_count")).isEqualTo(3);
        assertCountsConsistent(id);
    }

    @Test
    void resumeByAnotherAdminRunsAsThem() throws Exception {
        List<String> keys = devices(6, "d", true);
        sim.reply(keys, 0);
        String otherName = createUser(tenant, Roles.TENANT_ADMIN, false);
        String other = bearer(login(otherName, TEST_PASSWORD));
        long id = invokeJob("\"rate\":1");
        waitUntil("first done", () -> count(id, "succeeded_count") >= 1);

        jdbc.update("update app_user set status = 'DISABLED' where username = ?", adminName);
        waitUntil("permission pause", () -> "PAUSED".equals(state(id)));
        assertThat(job(id).get("pause_reason")).isEqualTo("PERMISSION");
        int before = commandsOf(id);

        control(other, id, "resume");
        assertThat(((Number) job(id).get("run_as_user_id")).longValue()).isEqualTo(userId(otherName));
        waitUntil("job completed", () -> "COMPLETED".equals(state(id)));
        assertThat(count(id, "succeeded_count")).isEqualTo(6);
        List<Map<String, Object>> after = jdbc.queryForList("select created_by, created_by_name from device_command "
                + "where batch_job_id = ? order by created_at offset ?", id, before);
        assertThat(after).isNotEmpty().allSatisfy(r -> {
            assertThat(((Number) r.get("created_by")).longValue()).isEqualTo(userId(otherName));
            assertThat(r.get("created_by_name")).isEqualTo(otherName + "（批量 #" + id + "）");
        });
        assertCountsConsistent(id);
    }

    @Test
    void trackingWindowClosesRunningAsUnknown() throws Exception {
        // SET_DESIRED：离线设备写入后等上线，跟踪期满仍未确认 → UNKNOWN(NOT_ACKED)
        devices(3, "s", false);
        long desired = desiredJob(80, null);
        waitUntil("desired job completed", () -> "COMPLETED".equals(state(desired)));
        assertThat(count(desired, "running_count")).isEqualTo(3);

        // INVOKE_SERVICE：在线不回执的设备 → UNKNOWN(NO_RESULT)；任务因截止时间已过先转 EXPIRED
        long other = newSite("跟踪测试二站");
        for (String label : List.of("v-1", "v-2")) {
            online(device(other, label));
        }
        long invoke = ((Number) JsonPath.read(createAt(admin, other, "INVOKE_SERVICE",
                "{\"service\":\"setValve\",\"params\":{\"open\":true}}", "\"rate\":100")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.id")).longValue();
        waitUntil("invoke issued", () -> count(invoke, "running_count") >= 2 && count(invoke, "pending_count") == 0);

        for (long id : List.of(desired, invoke)) {
            jdbc.update("update batch_job set deadline = now() - interval '11 minutes', "
                    + "tracking_until = now() - interval '1 minute' where id = ?", id);
        }
        waitUntil("desired tracking closed", () -> job(desired).get("lease_owner") == null
                && count(desired, "running_count") == 0);
        assertThat(count(desired, "unknown_count")).isEqualTo(3);
        assertThat(jdbc.queryForList("select distinct reason from batch_job_item where job_id = ?", String.class, desired))
                .containsExactly("NOT_ACKED");
        assertThat(state(desired)).isEqualTo("COMPLETED");
        assertCountsConsistent(desired);

        waitUntil("invoke tracking closed", () -> job(invoke).get("lease_owner") == null
                && count(invoke, "running_count") == 0);
        assertThat(state(invoke)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForList("select distinct reason from batch_job_item where job_id = ? and state = 'UNKNOWN'",
                String.class, invoke)).containsExactly("NO_RESULT");
        assertCountsConsistent(invoke);

        // 收口后不再认领
        Thread.sleep(600);
        assertThat(job(invoke).get("lease_owner")).isNull();
        assertThat(job(desired).get("lease_owner")).isNull();
    }

    @Test
    void impersonatedJobRunsAsPlatformAdmin() throws Exception {
        List<String> keys = devices(2, "d", true);
        sim.reply(keys, 0);
        String body = mvc.perform(post("/api/v1/platform/tenants/{c}/enter", tenantCode(tenant))
                        .header(HttpHeaders.AUTHORIZATION, bearer(loginAsPlatformAdmin())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String token = bearer(JsonPath.read(body, "$.accessToken"));
        long id = createJob(token, "INVOKE_SERVICE", "{\"service\":\"setValve\",\"params\":{\"open\":true}}", null);

        waitUntil("job completed", () -> "COMPLETED".equals(state(id)));
        assertThat(count(id, "succeeded_count")).isEqualTo(2);
        assertThat(jdbc.queryForList("select distinct created_by from device_command where batch_job_id = ?", Long.class, id))
                .containsExactly(userId(PLATFORM_ADMIN));
        assertThat(jdbc.queryForList("select distinct impersonated from device_command where batch_job_id = ?",
                Boolean.class, id)).containsExactly(true);
        assertCountsConsistent(id);
    }

    @Test
    void rotateSecretHappyPath() throws Exception {
        List<String> keys = rotDevices(5, "r", true);
        Map<String, String> before = Map.copyOf(sim.secrets);
        long id = createJob(admin, "ROTATE_SECRET", "{}", "\"rate\":100");

        // 设备按协议解出新密钥、经总线确认、再以新密钥鉴权，提升后轮换完成
        waitUntil("job completed", Duration.ofSeconds(60), () -> "COMPLETED".equals(state(id)));
        assertThat(count(id, "succeeded_count")).isEqualTo(5);
        assertThat(rotationsOf(id)).hasSize(5).allSatisfy(r -> {
            assertThat(r.get("state")).isEqualTo("COMPLETED");
            assertThat((String) r.get("created_by_name")).isEqualTo(adminName + "（批量 #" + id + "）");
        });
        for (String k : keys) {
            Map<String, Object> it = item(id, k);
            assertThat(it.get("state")).isEqualTo("SUCCEEDED");
            assertThat((String) it.get("ref_id")).startsWith("r-");
            // 旧密钥已失效，新密钥可用
            assertThat(mqttAuth.authenticate(k, k, before.get(k)).allow()).isFalse();
            assertThat(mqttAuth.authenticate(k, k, sim.secrets.get(k)).allow()).isTrue();
            assertThat(sim.secrets.get(k)).isNotEqualTo(before.get(k));
        }
        assertCountsConsistent(id);
    }

    @Test
    void rotateOfflineDeferredWithoutToken() throws Exception {
        List<String> keys = rotDevices(3, "r", true);
        String late = keys.get(1);
        offline(late);
        long id = createJob(admin, "ROTATE_SECRET", "{}", "\"rate\":100");

        waitUntil("online devices done", Duration.ofSeconds(60), () -> items(id, "SUCCEEDED") == 2);
        Map<String, Object> waiting = item(id, late);
        assertThat(waiting.get("state")).isEqualTo("PENDING");
        assertThat(waiting.get("reason")).isEqualTo("DEVICE_OFFLINE");
        assertThat(rotationsOf(id)).noneMatch(r -> late.equals(r.get("device_key")));
        assertThat(state(id)).isEqualTo("RUNNING");
        assertCountsConsistent(id);

        online(late);
        waitUntil("job completed", Duration.ofSeconds(60), () -> "COMPLETED".equals(state(id)));
        assertThat(item(id, late).get("state")).isEqualTo("SUCCEEDED");
        // 离线检查不认领：只有上线后那一次真正的发起计入尝试次数
        assertThat(((Number) item(id, late).get("attempts")).intValue()).isEqualTo(1);
        assertThat(rotationsOf(id)).hasSize(3);
        assertCountsConsistent(id);
    }

    @Test
    void rotateRejectCountsAsFailureAndPauses() throws Exception {
        List<String> keys = rotDevices(30, "r", true);
        keys.forEach(k -> sim.rotReject.put(k, 1));
        long id = createJob(admin, "ROTATE_SECRET", "{}", "\"rate\":5,\"maxInFlight\":5");

        waitUntil("threshold pause", Duration.ofSeconds(60), () -> "PAUSED".equals(state(id)));
        assertThat(job(id).get("pause_reason")).isEqualTo("THRESHOLD");
        assertThat(count(id, "failed_count")).isGreaterThanOrEqualTo(10);
        assertThat(count(id, "pending_count")).isPositive();
        waitUntil("in-flight drained", Duration.ofSeconds(30), () -> count(id, "running_count") == 0);
        assertThat(jdbc.queryForList("select distinct reason from batch_job_item where job_id = ? and state = 'FAILED'",
                String.class, id)).containsExactly("REJECTED");
        assertThat(jdbc.queryForList("select distinct detail from batch_job_item where job_id = ? and state = 'FAILED'",
                String.class, id)).containsExactly("code=1: 设备拒绝");
        // 被拒绝的设备仍用旧密钥，待生效列已清空
        assertThat(jdbc.queryForObject("select count(*) from device where tenant_id = ? and pending_rotation_id is not null",
                Integer.class, tenant)).isZero();
        assertCountsConsistent(id);
    }

    @Test
    void rotateNoAckCountsAsFailure() throws Exception {
        List<String> keys = rotDevices(3, "r", true);
        sim.rotSilent.addAll(keys);
        long id = createJob(admin, "ROTATE_SECRET", "{}", "\"rate\":100");
        // 等轮换记录本身落库：设备记录先置 RUNNING 再发起轮换，只看 running_count 会在第三条轮换提交前就往下走
        waitUntil("rotations issued", Duration.ofSeconds(60),
                () -> count(id, "running_count") == 3 && rotationsOf(id).size() == 3);

        // 确认超时：把轮换的创建时间拨到 1 小时前，由清扫记为 EXPIRED(NO_ACK)
        jdbc.update("update device_credential_rotation set created_at = now() - interval '1 hour' where batch_job_id = ?", id);
        ReflectionTestUtils.invokeMethod(sweeper, "runOnce");

        waitUntil("job completed", Duration.ofSeconds(60), () -> "COMPLETED".equals(state(id)));
        assertThat(count(id, "failed_count")).isEqualTo(3);
        assertThat(jdbc.queryForList("select distinct reason from batch_job_item where job_id = ?", String.class, id))
                .containsExactly("NO_ACK");
        assertCountsConsistent(id);
    }

    @Test
    void rotationExpiryCappedByTracking() throws Exception {
        List<String> keys = rotDevices(1, "r", true);
        sim.rotSilent.addAll(keys);
        long id = createJob(admin, "ROTATE_SECRET", "{}", "\"deadlineHours\":1");
        waitUntil("rotation issued", Duration.ofSeconds(60), () -> rotationsOf(id).size() == 1);

        // 轮换有效期（缺省 24 小时）被任务跟踪截止（截止 1 小时 + 宽限 10 分钟）截短
        long expires = ((java.sql.Timestamp) rotationsOf(id).getFirst().get("expires_at")).getTime();
        long tracking = ((java.sql.Timestamp) job(id).get("tracking_until")).getTime();
        assertThat(Math.abs(expires - tracking)).isLessThan(2000);
    }

    @Test
    void dispatchFailureIsFailed() throws Exception {
        rotDevices(1, "r", true);
        // 清身份缓存失败视同下发失败：轮换随即作废
        DeviceIdentityCache broken = mock(DeviceIdentityCache.class);
        doThrow(new IllegalStateException("redis down")).doNothing().when(broken).evict(anyString());
        Object original = ReflectionTestUtils.getField(rotationService, "identityCache");
        ReflectionTestUtils.setField(rotationService, "identityCache", broken);
        long id;
        try {
            id = createJob(admin, "ROTATE_SECRET", "{}", null);
            waitUntil("job completed", Duration.ofSeconds(60), () -> "COMPLETED".equals(state(id)));
        } finally {
            ReflectionTestUtils.setField(rotationService, "identityCache", original);
        }
        assertThat(count(id, "failed_count")).isEqualTo(1);
        assertThat(jdbc.queryForList("select distinct reason from batch_job_item where job_id = ?", String.class, id))
                .containsExactly("DISPATCH_FAILED");
        Map<String, Object> rotation = rotationsOf(id).getFirst();
        assertThat(rotation.get("state")).isEqualTo("CANCELLED");
        assertThat(rotation.get("reason")).isEqualTo("DISPATCH_FAILED");
        assertCountsConsistent(id);
    }

    @Test
    void upgradeHappyPath() throws Exception {
        List<String> keys = devices(5, "u", true);
        sim.ota.addAll(keys);
        long pkg = otaPackage("1.2.0");
        long id = upgradeJob(pkg, "\"rate\":100");

        // 设备经总线报进度、再以目标版本 inform：升级 SUCCEEDED，执行记录 SUCCEEDED
        waitUntil("job completed", Duration.ofSeconds(60), () -> "COMPLETED".equals(state(id)));
        assertThat(count(id, "succeeded_count")).isEqualTo(5);
        assertThat(upgradesOf(id)).hasSize(5).allSatisfy(u -> {
            assertThat(u.get("state")).isEqualTo("SUCCEEDED");
            assertThat(u.get("target_version")).isEqualTo("1.2.0");
            assertThat((String) u.get("created_by_name")).isEqualTo(adminName + "（批量 #" + id + "）");
        });
        for (String k : keys) {
            Map<String, Object> it = item(id, k);
            assertThat(it.get("state")).isEqualTo("SUCCEEDED");
            assertThat((String) it.get("ref_id")).startsWith("u-");
            assertThat(jdbc.queryForObject("select firmware_version from device where device_key = ?", String.class, k))
                    .isEqualTo("1.2.0");
        }
        // 任务视图带目标版本，载荷规范化后含缺省有效期
        String body = mvc.perform(get("/api/v1/batch-jobs/{id}", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat((String) JsonPath.read(body, "$.targetVersion")).isEqualTo("1.2.0");
        assertThat(((Number) JsonPath.read(body, "$.payload.timeoutMinutes")).intValue()).isEqualTo(60);
        assertCountsConsistent(id);
    }

    @Test
    void upgradeOfflineDeferredWithoutToken() throws Exception {
        List<String> keys = devices(3, "u", true);
        sim.ota.addAll(keys);
        String late = keys.get(1);
        offline(late);
        long id = upgradeJob(otaPackage("1.2.0"), "\"rate\":100");

        waitUntil("online devices done", Duration.ofSeconds(60), () -> items(id, "SUCCEEDED") == 2);
        Map<String, Object> waiting = item(id, late);
        assertThat(waiting.get("state")).isEqualTo("PENDING");
        assertThat(waiting.get("reason")).isEqualTo("DEVICE_OFFLINE");
        assertThat(upgradesOf(id)).noneMatch(u -> late.equals(u.get("device_key")));
        assertThat(state(id)).isEqualTo("RUNNING");
        assertCountsConsistent(id);

        online(late);
        waitUntil("job completed", Duration.ofSeconds(60), () -> "COMPLETED".equals(state(id)));
        assertThat(item(id, late).get("state")).isEqualTo("SUCCEEDED");
        // 离线检查不认领：只有上线后那一次真正的发起计入尝试次数
        assertThat(((Number) item(id, late).get("attempts")).intValue()).isEqualTo(1);
        assertThat(upgradesOf(id)).hasSize(3);
        assertCountsConsistent(id);
    }

    @Test
    void upgradeAlreadyAtVersionSkipped() throws Exception {
        List<String> keys = devices(2, "u", true);
        sim.ota.addAll(keys);
        jdbc.update("update device set firmware_version = '1.2.0' where device_key = ?", keys.get(0));
        long id = upgradeJob(otaPackage("1.2.0"), "\"rate\":100");

        waitUntil("job completed", Duration.ofSeconds(60), () -> "COMPLETED".equals(state(id)));
        assertThat(item(id, keys.get(0))).containsEntry("state", "SKIPPED").containsEntry("reason", "ALREADY_AT_VERSION");
        assertThat(item(id, keys.get(1)).get("state")).isEqualTo("SUCCEEDED");
        assertThat(upgradesOf(id)).hasSize(1);
        assertCountsConsistent(id);
    }

    @Test
    void deviceFailureCountsAndPausesOnThreshold() throws Exception {
        List<String> keys = devices(30, "u", true);
        sim.ota.addAll(keys);
        keys.forEach(k -> sim.otaFail.put(k, 7));
        long id = upgradeJob(otaPackage("1.2.0"), "\"rate\":5,\"maxInFlight\":5");

        waitUntil("threshold pause", Duration.ofSeconds(60), () -> "PAUSED".equals(state(id)));
        assertThat(job(id).get("pause_reason")).isEqualTo("THRESHOLD");
        assertThat(count(id, "failed_count")).isGreaterThanOrEqualTo(10);
        assertThat(count(id, "pending_count")).isPositive();
        waitUntil("in-flight drained", Duration.ofSeconds(30), () -> count(id, "running_count") == 0);
        assertThat(jdbc.queryForList("select distinct reason from batch_job_item where job_id = ? and state = 'FAILED'",
                String.class, id)).containsExactly("DEVICE_FAILED");
        assertThat(jdbc.queryForList("select distinct detail from batch_job_item where job_id = ? and state = 'FAILED'",
                String.class, id)).containsExactly("code=7: 安装失败");
        assertCountsConsistent(id);
    }

    @Test
    void noAckCountsAsFailure() throws Exception {
        devices(3, "u", true); // 不响应升级
        long id = upgradeJob(otaPackage("1.2.0"), "\"rate\":100");
        waitUntil("upgrades issued", Duration.ofSeconds(60), () -> count(id, "running_count") == 3);

        // 确认超时：把通知时间拨到 1 小时前，由清扫记为 TIMED_OUT(NO_ACK)
        jdbc.update("update device_ota_upgrade set notified_at = now() - interval '1 hour' where batch_job_id = ?", id);
        ReflectionTestUtils.invokeMethod(otaSweeper, "runOnce");

        waitUntil("job completed", Duration.ofSeconds(60), () -> "COMPLETED".equals(state(id)));
        assertThat(count(id, "failed_count")).isEqualTo(3);
        assertThat(jdbc.queryForList("select distinct reason from batch_job_item where job_id = ?", String.class, id))
                .containsExactly("NO_ACK");
        assertCountsConsistent(id);
    }

    @Test
    void timedOutUpgradeRewrittenToSuccess() throws Exception {
        List<String> keys = devices(1, "u", true);
        String k = keys.getFirst();
        sim.ota.add(k);
        sim.otaStall.add(k); // 只报进度，不 inform
        long id = upgradeJob(otaPackage("1.2.0"), "\"rate\":100");
        waitUntil("upgrade in progress", Duration.ofSeconds(60),
                () -> upgradesOf(id).size() == 1 && "IN_PROGRESS".equals(upgradesOf(id).getFirst().get("state")));

        // 有效期已过：清扫记 TIMED_OUT(NO_RESULT)，执行记录 UNKNOWN(TIMED_OUT)，任务完成
        jdbc.update("update device_ota_upgrade set expires_at = now() - interval '1 second' where batch_job_id = ?", id);
        ReflectionTestUtils.invokeMethod(otaSweeper, "runOnce");
        waitUntil("job completed", Duration.ofSeconds(60), () -> "COMPLETED".equals(state(id)));
        assertThat(item(id, k)).containsEntry("state", "UNKNOWN").containsEntry("reason", "TIMED_OUT");

        // 设备之后以目标版本 inform：升级改写为成功，跟踪期内执行记录同步改写
        sim.publishOta(k, "{\"method\":\"inform\",\"version\":\"1.2.0\"}");
        waitUntil("rewritten", Duration.ofSeconds(60), () -> "SUCCEEDED".equals(item(id, k).get("state")));
        Map<String, Object> u = upgradesOf(id).getFirst();
        assertThat(u.get("state")).isEqualTo("SUCCEEDED");
        assertThat(u.get("late_result")).isEqualTo(true);
        assertThat(count(id, "unknown_count")).isZero();
        assertThat(count(id, "succeeded_count")).isEqualTo(1);
        assertCountsConsistent(id);
    }

    @Test
    void upgradeExpiryCappedByTracking() throws Exception {
        devices(1, "u", true); // 不响应
        long id = createJob(admin, "UPGRADE_FIRMWARE",
                "{\"packageId\":" + otaPackage("1.2.0") + ",\"timeoutMinutes\":1440}", "\"deadlineHours\":1");
        waitUntil("upgrade issued", Duration.ofSeconds(60), () -> upgradesOf(id).size() == 1);

        // 升级有效期（1440 分钟）被任务跟踪截止（截止 1 小时 + 宽限 10 分钟）截短
        long expires = ((java.sql.Timestamp) upgradesOf(id).getFirst().get("expires_at")).getTime();
        long tracking = ((java.sql.Timestamp) job(id).get("tracking_until")).getTime();
        assertThat(Math.abs(expires - tracking)).isLessThan(2000);
    }

    @Test
    void resumeAfterPackageDeletedIsRejected() throws Exception {
        List<String> keys = devices(2, "u", false); // 离线：留在待执行
        sim.ota.addAll(keys);
        long pkg = otaPackage("1.2.0");
        long id = upgradeJob(pkg, "\"rate\":100");
        waitUntil("offline deferred", Duration.ofSeconds(60),
                () -> "DEVICE_OFFLINE".equals(item(id, keys.getFirst()).get("reason")));

        // 包被删除（没有进行中的升级引用它）：下一轮暂停，原因 PACKAGE_DELETED，视图目标版本为 null
        jdbc.update("delete from ota_package where id = ?", pkg);
        waitUntil("package pause", Duration.ofSeconds(30), () -> "PAUSED".equals(state(id)));
        assertThat(job(id).get("pause_reason")).isEqualTo("PACKAGE_DELETED");
        String body = mvc.perform(get("/api/v1/batch-jobs/{id}", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat((Object) JsonPath.read(body, "$.targetVersion")).isNull();

        // 继续：409 PACKAGE_DELETED，任务保持暂停；设备上线也不会被发起
        keys.forEach(this::online);
        mvc.perform(post("/api/v1/batch-jobs/{id}/resume", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PACKAGE_DELETED"));
        Thread.sleep(3000);
        assertThat(state(id)).isEqualTo("PAUSED");
        assertThat(job(id).get("resumed_at")).isNull();
        assertThat(job(id).get("pause_reason")).isEqualTo("PACKAGE_DELETED");
        assertThat(upgradesOf(id)).isEmpty();
        assertThat(count(id, "pending_count")).isEqualTo(2);
        assertCountsConsistent(id);
    }
}
