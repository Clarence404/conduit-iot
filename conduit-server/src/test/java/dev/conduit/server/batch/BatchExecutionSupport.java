package dev.conduit.server.batch;

import dev.conduit.server.tenant.TenantContext;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.command.DownlinkCodec;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.mqttauth.MqttAuthService;
import dev.conduit.server.pipeline.PipelineRunner;
import org.springframework.data.domain.Range;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.command.CommandReplyParser.Reply;
import dev.conduit.server.command.CommandStatusUpdater;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.shadow.ShadowStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批量任务执行器集成测试的公共部分：每个测试一个租户（产品带可写属性 powerLimit 与服务 setValve）、按站点建设备、
 * 在线状态直接写 Redis、经接口创建与控制任务，以及「模拟设备」{@link DeviceSim}：
 * 在后台线程里按真实 A1 / A2 的状态改写路径回执指令（{@link CommandStatusUpdater#applyReply}）与确认 / 拒绝期望值
 * （{@link ShadowStore#applyAck} / {@link ShadowStore#applyReject}），只对在线设备确认期望值。
 * <p>{@link DeviceSim} 也模拟「轮换密钥」的设备侧：{@link #rotDevices} 建带真实密钥的设备后，轮换发起时它按协议用旧密钥解出新密钥、
 * 经上行总线确认（或拒绝 / 静默），确认后再用新密钥鉴权完成提升。
 * <p>{@link DeviceSim} 还模拟「固件升级」的设备侧（{@link DeviceSim#ota}）：收到进行中的升级后经上行总线报 DOWNLOADING 进度，
 * 再以目标版本 {@code inform}（成功）、报 FAILED（{@link DeviceSim#otaFail}）或只报进度不 inform（{@link DeviceSim#otaStall}）。
 * 不在 {@code ota} 中的设备不响应（用于确认超时）。
 * <p>{@link #assertCountsConsistent} 在一条 SQL 中同时读任务计数与设备记录的状态分布（同一快照），断言两者一致且合计等于 total。
 */
abstract class BatchExecutionSupport extends IntegrationTestBase {

    private static final Logger log = LoggerFactory.getLogger(BatchExecutionSupport.class);

    @Autowired
    protected PresenceStore presence;

    @Autowired
    protected CommandStatusUpdater commandUpdater;

    @Autowired
    protected ShadowStore shadowStore;

    @Autowired
    protected MessageBus bus;

    @Autowired
    protected PipelineRunner pipelineRunner;

    @Autowired
    protected MqttAuthService mqttAuth;

    @Autowired
    protected DownlinkBusProperties downProps;

    protected long tenant;
    protected String adminName;
    protected String admin;
    protected String productKey;
    protected long project;
    protected String projectCode;
    protected long site;
    protected DeviceSim sim;

    /** 建租户、管理员、项目 / 站点与产品；启动模拟设备。子类在 @BeforeEach 中调用。 */
    protected void setUpTenant() throws Exception {
        tenant = createTenant("bx-");
        adminName = createUser(tenant, Roles.TENANT_ADMIN, false);
        admin = bearer(login(adminName, TEST_PASSWORD));
        projectCode = unique("p");
        project = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '执行测试项目') returning id",
                Long.class, tenant, projectCode);
        site = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '执行测试站') returning id",
                Long.class, tenant, project, unique("s"));
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '光伏逆变器（执行测试）')", tenant, productKey);
        insertProperty(productKey, "powerLimit", "有功限值", "INT", "%", 0.0, 100.0, null, null);
        jdbc.update("update product_property set writable = true where identifier = 'powerLimit' "
                + "and product_id = (select id from product where product_key = ?)", productKey);
        jdbc.update("insert into product_service (tenant_id, product_id, identifier, name, input_params, timeout_seconds) "
                        + "select tenant_id, id, 'setValve', '开关阀', cast(? as jsonb), 10 from product where product_key = ?",
                "[{\"identifier\":\"open\",\"name\":\"开阀\",\"dataType\":\"BOOL\",\"required\":true}]", productKey);
        sim = new DeviceSim(tenant);
        sim.start();
    }

    @AfterEach
    void stopSim() {
        if (sim != null) {
            sim.stop();
        }
    }

    protected String key(String label) {
        return "t" + tenant + "-" + label;
    }

    /** 在给定站点下建一台启用设备，返回 deviceKey。 */
    protected String device(long siteId, String label) {
        String k = key(label);
        jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, ?, ?, ?, repeat('0', 64), repeat('0', 32), 'ENABLED' from product where product_key = ?",
                tenant, siteId, k, "设备 " + label, productKey);
        return k;
    }

    /** 建 n 台设备（标签 prefix-00…），按标签排序即执行顺序；online 为 true 时置为在线。 */
    protected List<String> devices(int n, String prefix, boolean online) {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String k = device(site, "%s-%03d".formatted(prefix, i));
            if (online) {
                online(k);
            }
            keys.add(k);
        }
        return keys;
    }

    /**
     * 建 n 台带真实密钥的启用设备（轮换密钥用，标签 prefix-000…），明文密钥登记给模拟设备；online 为 true 时置为在线。
     */
    protected List<String> rotDevices(int n, String prefix, boolean online) {
        return rotDevices(site, n, prefix, online);
    }

    /** 同 {@link #rotDevices(int, String, boolean)}，设备建在给定站点。 */
    protected List<String> rotDevices(long siteId, int n, String prefix, boolean online) {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String k = key("%s-%03d".formatted(prefix, i));
            String secret = "old-" + unique("s");
            String salt = secretHasher.newSalt();
            jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status) "
                            + "select ?, id, ?, ?, ?, ?, ?, 'ENABLED' from product where product_key = ?",
                    tenant, siteId, k, "设备 " + prefix + i, secretHasher.hash(secret, salt), salt, productKey);
            sim.secrets.put(k, secret);
            if (online) {
                online(k);
            }
            keys.add(k);
        }
        return keys;
    }

    /** 为本产品建一个固件包（只有元数据，批量发起不读内容），返回包 id。 */
    protected long otaPackage(String version) {
        return jdbc.queryForObject("insert into ota_package (tenant_id, product_id, version, file_name, size_bytes, "
                + "sha256, created_by_name) select tenant_id, id, ?, 'fw.bin', 3, repeat('a', 64), '测试员' "
                + "from product where product_key = ? returning id", Long.class, version, productKey);
    }

    /** 以给定固件包创建批量升级任务。 */
    protected long upgradeJob(long packageId, String extra) throws Exception {
        return createJob(admin, "UPGRADE_FIRMWARE", "{\"packageId\":" + packageId + "}", extra);
    }

    /** 本任务为设备建的升级记录（按创建先后）。 */
    protected List<Map<String, Object>> upgradesOf(long jobId) {
        return jdbc.queryForList("select u.*, d.device_key from device_ota_upgrade u "
                + "join device d on d.id = u.device_id where u.batch_job_id = ? order by u.created_at", jobId);
    }

    /** 本任务为设备建的轮换记录（按创建先后）的某一列。 */
    protected List<Map<String, Object>> rotationsOf(long jobId) {
        return jdbc.queryForList("select r.*, d.device_key from device_credential_rotation r "
                + "join device d on d.id = r.device_id where r.batch_job_id = ? order by r.created_at", jobId);
    }

    protected void online(String deviceKey) {
        presence.apply(deviceKey, true, System.currentTimeMillis(), "10.0.0.1");
    }

    protected void offline(String deviceKey) {
        presence.apply(deviceKey, false, System.currentTimeMillis(), "");
    }

    protected long deviceId(String deviceKey) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, deviceKey);
    }

    protected ResultActions create(String token, String type, String payload, String extra) throws Exception {
        return createAt(token, site, type, payload, extra);
    }

    /** 以给定站点为圈选范围创建任务。 */
    protected ResultActions createAt(String token, long siteId, String type, String payload, String extra) throws Exception {
        String body = """
                {"name":"执行测试","type":"%s","productKey":"%s","target":{"siteId":%d},"payload":%s%s}
                """.formatted(type, productKey, siteId, payload, extra == null ? "" : "," + extra);
        return mvc.perform(post("/api/v1/batch-jobs").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    protected long createJob(String token, String type, String payload, String extra) throws Exception {
        String response = create(token, type, payload, extra).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return ((Number) JsonPath.read(response, "$.id")).longValue();
    }

    /** 新建一个站点（同一项目下），返回 id。 */
    protected long newSite(String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, project, unique("s"), name);
    }

    protected long invokeJob(String extra) throws Exception {
        return createJob(admin, "INVOKE_SERVICE", "{\"service\":\"setValve\",\"params\":{\"open\":true}}", extra);
    }

    protected long desiredJob(int value, String extra) throws Exception {
        return createJob(admin, "SET_DESIRED", "{\"desired\":{\"powerLimit\":" + value + "}}", extra);
    }

    /**
     * 不经接口直接写库建一个 RUNNING 任务（只读授权模式下接口拒绝写入时用），目标为本站点内全部启用设备，按 device_key 排序。
     *
     * @return 任务 id
     */
    protected long insertJob(String type, String payload, long runAsUserId) {
        List<Map<String, Object>> targets = jdbc.queryForList("select id, device_key from device where tenant_id = ? "
                + "and site_id = ? and status = 'ENABLED' order by device_key", tenant, site);
        long id = jdbc.queryForObject("insert into batch_job (tenant_id, name, type, product_id, product_key, payload, "
                        + "scope_project_id, scope_site_id, deadline, tracking_until, state, total, pending_count, "
                        + "run_as_user_id, created_by, created_by_name, started_at) "
                        + "select ?, '直接写库的任务', ?, id, product_key, cast(? as jsonb), ?, ?, now() + interval '1 hour', "
                        + "now() + interval '70 minutes', 'RUNNING', ?, ?, ?, ?, 'test', now() "
                        + "from product where product_key = ? returning id",
                Long.class, tenant, type, payload, project, site, targets.size(), targets.size(), runAsUserId,
                runAsUserId, productKey);
        int seq = 0;
        for (Map<String, Object> d : targets) {
            jdbc.update("insert into batch_job_item (job_id, tenant_id, device_id, device_key, seq, state) "
                    + "values (?, ?, ?, ?, ?, 'PENDING')", id, tenant, d.get("id"), d.get("device_key"), ++seq);
        }
        return id;
    }

    protected void control(String token, long id, String action) throws Exception {
        mvc.perform(post("/api/v1/batch-jobs/{id}/" + action, id).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk());
    }

    protected Map<String, Object> job(long id) {
        return jdbc.queryForMap("select * from batch_job where id = ?", id);
    }

    protected String state(long id) {
        return (String) job(id).get("state");
    }

    protected int count(long id, String column) {
        return ((Number) job(id).get(column)).intValue();
    }

    protected Map<String, Object> item(long id, String deviceKey) {
        return jdbc.queryForMap("select * from batch_job_item where job_id = ? and device_key = ?", id, deviceKey);
    }

    protected int items(long id, String state) {
        return jdbc.queryForObject("select count(*) from batch_job_item where job_id = ? and state = ?", Integer.class,
                id, state);
    }

    protected int commandsOf(long id) {
        return jdbc.queryForObject("select count(*) from device_command where batch_job_id = ?", Integer.class, id);
    }

    protected int commandsFor(long id, String deviceKey) {
        return jdbc.queryForObject("select count(*) from device_command where batch_job_id = ? and device_key = ?",
                Integer.class, id, deviceKey);
    }

    /** 等待条件成立（默认最多 30 秒）。 */
    protected void waitUntil(String what, Supplier<Boolean> condition) {
        waitUntil(what, Duration.ofSeconds(30), condition);
    }

    protected void waitUntil(String what, Duration atMost, Supplier<Boolean> condition) {
        await(what).atMost(atMost).pollInterval(Duration.ofMillis(100)).until(condition::get);
    }

    /** 任务计数与设备记录的状态分布一致，各项之和等于 total（同一条 SQL，同一快照）。 */
    protected void assertCountsConsistent(long id) {
        Map<String, Object> r = jdbc.queryForMap("""
                select j.total, j.pending_count, j.running_count, j.succeeded_count, j.failed_count, j.skipped_count,
                       j.unknown_count,
                       (select count(*) from batch_job_item i where i.job_id = j.id) as items_total,
                       (select count(*) from batch_job_item i where i.job_id = j.id and i.state = 'PENDING') as pending_items,
                       (select count(*) from batch_job_item i where i.job_id = j.id and i.state = 'RUNNING') as running_items,
                       (select count(*) from batch_job_item i where i.job_id = j.id and i.state = 'SUCCEEDED') as succeeded_items,
                       (select count(*) from batch_job_item i where i.job_id = j.id and i.state = 'FAILED') as failed_items,
                       (select count(*) from batch_job_item i where i.job_id = j.id and i.state = 'SKIPPED') as skipped_items,
                       (select count(*) from batch_job_item i where i.job_id = j.id and i.state = 'UNKNOWN') as unknown_items
                  from batch_job j where j.id = ?
                """, id);
        for (String s : List.of("pending", "running", "succeeded", "failed", "skipped", "unknown")) {
            assertThat(((Number) r.get(s + "_count")).longValue()).as("job %d %s", id, s)
                    .isEqualTo(((Number) r.get(s + "_items")).longValue());
        }
        long sum = List.of("pending", "running", "succeeded", "failed", "skipped", "unknown").stream()
                .mapToLong(s -> ((Number) r.get(s + "_count")).longValue()).sum();
        assertThat(sum).as("job %d sum", id).isEqualTo(((Number) r.get("total")).longValue());
        assertThat(((Number) r.get("items_total")).longValue()).isEqualTo(((Number) r.get("total")).longValue());
    }

    /**
     * 模拟设备：每 100 毫秒按策略回执本租户未结束的指令、确认或拒绝在线设备尚未确认的期望值。
     * 指令回执码按设备设置（未设置的设备不回执）；期望值默认确认，设置了拒绝码的设备拒绝，静默设备不响应。
     */
    protected final class DeviceSim {
        private final long tenantId;
        /** 设备 → 指令回执码；没有的不回执。 */
        final Map<String, Integer> replyCode = new ConcurrentHashMap<>();
        /** 设备 → 拒绝期望值的码；没有的确认。 */
        final Map<String, Integer> rejectCode = new ConcurrentHashMap<>();
        /** 不响应期望值的设备。 */
        final Set<String> silent = ConcurrentHashMap.newKeySet();
        /** 轮换用设备 → 当前明文密钥（提升后更新为新密钥）。 */
        final Map<String, String> secrets = new ConcurrentHashMap<>();
        /** 设备 → 拒绝新密钥的确认码（非 0）；没有的确认保存成功（0）。 */
        final Map<String, Integer> rotReject = new ConcurrentHashMap<>();
        /** 收到新密钥后不确认的设备。 */
        final Set<String> rotSilent = ConcurrentHashMap.newKeySet();
        /** 确认后不用新密钥重连的设备。 */
        final Set<String> noReconnect = ConcurrentHashMap.newKeySet();
        /** 响应固件升级的设备；不在其中的不响应。 */
        final Set<String> ota = ConcurrentHashMap.newKeySet();
        /** 设备 → 升级失败码（非 0）：报 DOWNLOADING 后报 FAILED。 */
        final Map<String, Integer> otaFail = new ConcurrentHashMap<>();
        /** 只报进度、不以目标版本 inform 的设备（结果未知）。 */
        final Set<String> otaStall = ConcurrentHashMap.newKeySet();
        private final Set<String> otaHandled = ConcurrentHashMap.newKeySet();
        private final Set<String> acked = ConcurrentHashMap.newKeySet();
        private final Map<String, String> newSecrets = new ConcurrentHashMap<>();
        private ScheduledExecutorService timer;

        DeviceSim(long tenantId) {
            this.tenantId = tenantId;
        }

        /** 让这些设备对指令回执给定码。 */
        void reply(List<String> keys, int code) {
            keys.forEach(k -> replyCode.put(k, code));
        }

        void start() {
            timer = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "batch-device-sim");
                t.setDaemon(true);
                return t;
            });
            timer.scheduleWithFixedDelay(this::tickQuietly, 100, 100, TimeUnit.MILLISECONDS);
        }

        void stop() {
            timer.shutdownNow();
            try {
                timer.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void tickQuietly() {
            try {
                tick();
            } catch (RuntimeException e) {
                log.debug("device sim tick failed: {}", e.toString());
            }
        }

        /** 设备侧的轮换：PENDING 的按协议解出新密钥后确认 / 拒绝，ACKED 的用新密钥重连；最后处理上行总线。 */
        private void rotationTick() {
            if (secrets.isEmpty()) {
                return;
            }
            for (Map<String, Object> r : jdbc.queryForList("select r.id, r.state, d.device_key from device_credential_rotation r "
                    + "join device d on d.id = r.device_id where r.tenant_id = ? and r.state in ('PENDING', 'ACKED')", tenantId)) {
                String k = (String) r.get("device_key");
                String id = (String) r.get("id");
                String old = secrets.get(k);
                if (old == null) {
                    continue;
                }
                if ("PENDING".equals(r.get("state"))) {
                    if (rotSilent.contains(k) || !acked.add(id)) {
                        continue;
                    }
                    int code = rotReject.getOrDefault(k, 0);
                    String json = "{\"id\":\"" + id + "\",\"code\":" + code + (code == 0 ? "" : ",\"message\":\"设备拒绝\"") + "}";
                    bus.publish(new RawMessage(productKey, k, MessageType.CREDENTIAL_ACK,
                            json.getBytes(StandardCharsets.UTF_8), System.currentTimeMillis(), Map.of()));
                } else if (!noReconnect.contains(k)) {
                    String fresh = newSecrets.computeIfAbsent(id, i -> decryptNewSecret(old, k, i));
                    if (fresh != null && mqttAuth.authenticate(k, k, fresh).allow()) {
                        secrets.put(k, fresh);
                    }
                }
            }
            while (pipelineRunner.pollOnce() > 0) {
                // 处理本轮发布的确认
            }
        }

        /** 按 spec 4.3 只用旧明文密钥与下行条目解出新密钥（不借助平台代码）；条目还没有写入返回 null。 */
        private String decryptNewSecret(String oldSecret, String deviceKey, String rotationId) {
            try {
                if (!Boolean.TRUE.equals(redis.hasKey(downProps.streamKey()))) {
                    return null;
                }
                for (var rec : redis.opsForStream().range(downProps.streamKey(), Range.unbounded())) {
                    Map<String, String> fields = new LinkedHashMap<>();
                    rec.getValue().forEach((f, v) -> fields.put(String.valueOf(f), String.valueOf(v)));
                    DownlinkCommand c = DownlinkCodec.fromFields(fields);
                    if (c.kind() != DownlinkCommand.Kind.CREDENTIAL || !rotationId.equals(c.commandId())) {
                        continue;
                    }
                    JsonNode body = new ObjectMapper().readTree(c.payload());
                    String h = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                            .digest((body.get("salt").asText() + oldSecret).getBytes(StandardCharsets.UTF_8)));
                    byte[] key = MessageDigest.getInstance("SHA-256")
                            .digest(("conduit-credential-v1:" + h).getBytes(StandardCharsets.UTF_8));
                    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                    cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                            new GCMParameterSpec(128, Base64.getDecoder().decode(body.get("nonce").asText())));
                    cipher.updateAAD((deviceKey + "|" + body.get("id").asText()).getBytes(StandardCharsets.UTF_8));
                    return new String(cipher.doFinal(Base64.getDecoder().decode(body.get("ciphertext").asText())),
                            StandardCharsets.UTF_8);
                }
                return null;
            } catch (Exception e) {
                log.debug("device sim cannot decrypt rotation {}: {}", rotationId, e.toString());
                return null;
            }
        }

        /** 设备侧的升级：每个进行中的升级只处理一次，经上行总线报进度、再 inform 或报失败；最后处理上行总线。 */
        private void otaTick() {
            if (ota.isEmpty()) {
                return;
            }
            for (Map<String, Object> u : jdbc.queryForList("select u.id, u.target_version, d.device_key "
                    + "from device_ota_upgrade u join device d on d.id = u.device_id "
                    + "where u.tenant_id = ? and u.state in ('NOTIFIED', 'IN_PROGRESS')", tenantId)) {
                String k = (String) u.get("device_key");
                String id = (String) u.get("id");
                if (!ota.contains(k) || !otaHandled.add(id)) {
                    continue;
                }
                publishOta(k, "{\"method\":\"progress\",\"id\":\"" + id + "\",\"step\":\"DOWNLOADING\",\"percent\":50}");
                Integer fail = otaFail.get(k);
                if (fail != null) {
                    publishOta(k, "{\"method\":\"progress\",\"id\":\"" + id + "\",\"step\":\"FAILED\",\"code\":" + fail
                            + ",\"message\":\"安装失败\"}");
                } else if (!otaStall.contains(k)) {
                    publishOta(k, "{\"method\":\"inform\",\"version\":\"" + u.get("target_version") + "\"}");
                }
            }
            while (pipelineRunner.pollOnce() > 0) {
                // 处理本轮发布的进度与版本上报
            }
        }

        /** 经上行总线发布一条 up/ota 报文。 */
        void publishOta(String deviceKey, String json) {
            bus.publish(new RawMessage(productKey, deviceKey, MessageType.OTA, json.getBytes(StandardCharsets.UTF_8),
                    System.currentTimeMillis(), Map.of()));
        }

        private void tick() {
            rotationTick();
            otaTick();
            for (Map<String, Object> c : jdbc.queryForList("select id, device_key from device_command "
                    + "where tenant_id = ? and status in ('PENDING', 'SENT')", tenantId)) {
                String k = (String) c.get("device_key");
                Integer code = replyCode.get(k);
                if (code != null) {
                    commandUpdater.applyReply(tenantId, k, new Reply((String) c.get("id"), code,
                            code == 0 ? null : "自检失败", null));
                }
            }
            for (Map<String, Object> s : jdbc.queryForList("""
                    select s.device_id, s.version, d.device_key from device_shadow s
                      join device d on d.id = s.device_id
                     where s.tenant_id = ? and s.acked_version < s.version
                       and s.rejected_version is distinct from s.version
                    """, tenantId)) {
                String k = (String) s.get("device_key");
                boolean on = presence.get(k).map(Presence::online).orElse(false);
                if (!on || silent.contains(k)) {
                    continue;
                }
                long deviceId = ((Number) s.get("device_id")).longValue();
                long version = ((Number) s.get("version")).longValue();
                Integer reject = rejectCode.get(k);
                // 与上行处理器相同，影子确认 / 拒绝在设备所属租户的上下文中写入（租户拦截器要求）
                TenantContext.runAs(tenantId, () -> {
                    if (reject != null) {
                        shadowStore.applyReject(tenantId, deviceId, version, reject, "超出额定功率", "powerLimit",
                                Instant.now());
                    } else {
                        shadowStore.applyAck(tenantId, deviceId, version, Instant.now());
                    }
                });
            }
        }
    }
}
