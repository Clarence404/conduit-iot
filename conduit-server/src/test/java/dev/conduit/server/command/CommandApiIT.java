package dev.conduit.server.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.command.DownlinkCodec;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.common.command.DownlinkDelivery;
import dev.conduit.common.command.RedisDownlinkBus;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 指令下发与查询接口（默认 shadow 授权模式）：下发成功写 PENDING 记录并在提交后写下行流；离线 / 停用 / 超上限 / 服务不存在 /
 * 参数非法均不建记录；只读用户不能下发；跨租户 404；代入租户留痕；写流失败 503 且记录保持 PENDING；提交失败不写流；
 * 列表倒序、过滤与分页。enforce 模式见 {@link CommandApiEnforceIT}。
 * <p>本类用可切换失败的下行总线替身（{@link FlakyDownlinkConfig}），因此有独立的 Spring 上下文。
 */
class CommandApiIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    PresenceStore presence;

    @Autowired
    DownlinkBusProperties downProps;

    private String admin;

    @BeforeEach
    void setUp() throws Exception {
        admin = bearer(loginAsAdmin());
        FlakyDownlinkConfig.FAIL.set(false);
    }

    @AfterEach
    void reset() {
        FlakyDownlinkConfig.FAIL.set(false);
    }

    /** 建一台在线设备并为其产品定义服务 setValve（BOOL 参数 open 必填，超时 10 秒）。 */
    private TestDevice onlineDevice(long tenantId) {
        TestDevice d = createDevice(tenantId, "ENABLED");
        defineService(d.productKey(), "setValve", "设置阀门",
                "[{\"identifier\":\"open\",\"name\":\"开关\",\"dataType\":\"BOOL\",\"required\":true}]", 10);
        presence.apply(d.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        return d;
    }

    private void defineService(String productKey, String identifier, String name, String paramsJson, int timeout) {
        jdbc.update("insert into product_service (tenant_id, product_id, identifier, name, input_params, timeout_seconds) "
                + "select tenant_id, id, ?, ?, cast(? as jsonb), ? from product where product_key = ?",
                identifier, name, paramsJson, timeout, productKey);
    }

    private ResultActions issue(String token, String deviceKey, String body) throws Exception {
        return mvc.perform(post("/api/v1/devices/{dk}/commands", deviceKey)
                .header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static final String OPEN = "{\"service\":\"setValve\",\"params\":{\"open\":true}}";

    private int commandCount(String deviceKey) {
        return jdbc.queryForObject("select count(*) from device_command where device_key = ?", Integer.class, deviceKey);
    }

    /** 下行流中属于该设备的全部指令。 */
    private List<DownlinkCommand> downlinkFor(String deviceKey) {
        return redis.opsForStream().range(downProps.streamKey(), Range.unbounded()).stream()
                .map(r -> {
                    Map<String, String> fields = new LinkedHashMap<>();
                    r.getValue().forEach((k, v) -> fields.put(String.valueOf(k), String.valueOf(v)));
                    return DownlinkCodec.fromFields(fields);
                })
                .filter(c -> c.deviceKey().equals(deviceKey)).toList();
    }

    @Test
    void issueToOnlineDeviceRecordsPendingAndPublishesAfterCommit() throws Exception {
        TestDevice d = onlineDevice(defaultTenantId());
        String body = issue(admin, d.deviceKey(), "{\"service\":\"setValve\",\"params\":{\"open\":false}}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.service").value("setValve"))
                .andExpect(jsonPath("$.serviceName").value("设置阀门"))
                .andExpect(jsonPath("$.params.open").value(false))
                .andExpect(jsonPath("$.createdByName").value("admin"))
                .andExpect(jsonPath("$.impersonated").value(false))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(body, "$.id");
        assertThat(id).matches("^c-[0-9A-HJKMNP-TV-Z]{26}$");

        Map<String, Object> row = jdbc.queryForMap("select status, product_key, created_by_name, impersonated, "
                + "params::text as params, (extract(epoch from expires_at - created_at) * 1000)::bigint as ttl, "
                + "(extract(epoch from created_at) * 1000)::bigint as created, "
                + "(extract(epoch from expires_at) * 1000)::bigint as expires from device_command where id = ?", id);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("product_key")).isEqualTo(d.productKey());
        assertThat(row.get("created_by_name")).isEqualTo("admin");
        assertThat(row.get("impersonated")).isEqualTo(false);
        assertThat(row.get("ttl")).isEqualTo(10_000L);
        assertThat(JSON.readTree((String) row.get("params"))).isEqualTo(JSON.readTree("{\"open\":false}"));

        List<DownlinkCommand> down = downlinkFor(d.deviceKey());
        assertThat(down).hasSize(1);
        DownlinkCommand c = down.getFirst();
        assertThat(c.commandId()).isEqualTo(id);
        assertThat(c.productKey()).isEqualTo(d.productKey());
        assertThat(c.topic()).isEqualTo("down/service");
        assertThat(c.expiresAt()).isEqualTo(row.get("expires"));
        JsonNode payload = JSON.readTree(c.payload());
        assertThat(payload.fieldNames()).toIterable().containsExactly("id", "service", "params", "ts", "expiresAt");
        assertThat(payload.get("id").asText()).isEqualTo(id);
        assertThat(payload.get("service").asText()).isEqualTo("setValve");
        assertThat(payload.get("params")).isEqualTo(JSON.readTree("{\"open\":false}"));
        assertThat(payload.get("ts").asLong()).isEqualTo(row.get("created"));
        assertThat(payload.get("expiresAt").asLong()).isEqualTo(row.get("expires"));
    }

    @Test
    void offlineAndDisabledDevicesAreRejectedWithoutRecord() throws Exception {
        TestDevice unknown = onlineDevice(defaultTenantId());
        presence.delete(unknown.deviceKey());
        issue(admin, unknown.deviceKey(), OPEN).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_OFFLINE"));

        TestDevice offline = onlineDevice(defaultTenantId());
        presence.apply(offline.deviceKey(), false, System.currentTimeMillis() + 1, "");
        issue(admin, offline.deviceKey(), OPEN).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_OFFLINE"));

        TestDevice disabled = onlineDevice(defaultTenantId());
        jdbc.update("update device set status = 'DISABLED' where device_key = ?", disabled.deviceKey());
        issue(admin, disabled.deviceKey(), OPEN).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_DISABLED"));

        for (TestDevice d : List.of(unknown, offline, disabled)) {
            assertThat(commandCount(d.deviceKey())).isZero();
            assertThat(downlinkFor(d.deviceKey())).isEmpty();
        }
    }

    @Test
    void sixthUnfinishedCommandIsRejected() throws Exception {
        TestDevice d = onlineDevice(defaultTenantId());
        for (int i = 0; i < 5; i++) {
            issue(admin, d.deviceKey(), OPEN).andExpect(status().isAccepted());
        }
        issue(admin, d.deviceKey(), OPEN).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TOO_MANY_PENDING"));
        assertThat(commandCount(d.deviceKey())).isEqualTo(5);

        // 结束一条后又可以下发
        jdbc.update("update device_command set status = 'SUCCEEDED' where id = "
                + "(select id from device_command where device_key = ? order by id limit 1)", d.deviceKey());
        issue(admin, d.deviceKey(), OPEN).andExpect(status().isAccepted());
    }

    /** 设备不在线：中文与迁移前一致，英文按 Accept-Language 生成（国际化 A）。 */
    @Test
    void offlineEnglish() throws Exception {
        TestDevice d = onlineDevice(defaultTenantId());
        presence.delete(d.deviceKey());
        issue(admin, d.deviceKey(), OPEN).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_OFFLINE"))
                .andExpect(jsonPath("$.detail").value("设备不在线，不能下发指令"));
        mvc.perform(post("/api/v1/devices/{dk}/commands", d.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin).header(HttpHeaders.ACCEPT_LANGUAGE, "en")
                        .contentType(MediaType.APPLICATION_JSON).content(OPEN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DEVICE_OFFLINE"))
                .andExpect(jsonPath("$.detail").value("The device is offline; commands cannot be sent"));
    }

    /** 未结束指令已满：上限作为参数，中英文都带原始数字。 */
    @Test
    void tooManyPendingArgs() throws Exception {
        TestDevice d = onlineDevice(defaultTenantId());
        for (int i = 0; i < 5; i++) {
            issue(admin, d.deviceKey(), OPEN).andExpect(status().isAccepted());
        }
        issue(admin, d.deviceKey(), OPEN).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TOO_MANY_PENDING"))
                .andExpect(jsonPath("$.detail").value("该设备未结束的指令已达 5 条，请等待完成后再下发"));
        mvc.perform(post("/api/v1/devices/{dk}/commands", d.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin).header(HttpHeaders.ACCEPT_LANGUAGE, "en")
                        .contentType(MediaType.APPLICATION_JSON).content(OPEN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TOO_MANY_PENDING"))
                .andExpect(jsonPath("$.detail").value(
                        "This device already has 5 unfinished commands; wait for them to finish before sending more"));
    }

    @Test
    void unknownServiceIs404AndInvalidParamsAre400() throws Exception {
        TestDevice d = onlineDevice(defaultTenantId());
        issue(admin, d.deviceKey(), "{\"service\":\"reboot\",\"params\":{}}").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SERVICE_NOT_FOUND"));
        issue(admin, d.deviceKey(), "{\"service\":\"setValve\",\"params\":{\"open\":1}}")
                .andExpect(status().isBadRequest());
        issue(admin, d.deviceKey(), "{\"service\":\"setValve\",\"params\":{}}").andExpect(status().isBadRequest());
        assertThat(commandCount(d.deviceKey())).isZero();
    }

    @Test
    void shadowModeViewerCannotIssueButCanReadAndForeignDeviceIs404() throws Exception {
        TestDevice d = onlineDevice(defaultTenantId());
        String viewer = bearer(login(createUser(defaultTenantId(), Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        issue(viewer, d.deviceKey(), OPEN).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/devices/{dk}/commands", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));

        TestDevice foreign = onlineDevice(createTenant("cmd-"));
        issue(admin, foreign.deviceKey(), OPEN).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/devices/{dk}/commands", foreign.deviceKey()).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNotFound());
        assertThat(commandCount(d.deviceKey())).isZero();
        assertThat(commandCount(foreign.deviceKey())).isZero();
    }

    @Test
    void impersonatedPlatformAdminIsRecorded() throws Exception {
        long tenantId = createTenant("cmd-");
        TestDevice d = onlineDevice(tenantId);
        String body = mvc.perform(post("/api/v1/platform/tenants/{c}/enter", tenantCode(tenantId))
                        .header(HttpHeaders.AUTHORIZATION, bearer(loginAsPlatformAdmin())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String token = bearer(JsonPath.read(body, "$.accessToken"));

        String id = JsonPath.read(issue(token, d.deviceKey(), OPEN).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.impersonated").value(true))
                .andExpect(jsonPath("$.createdByName").value(PLATFORM_ADMIN))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id");
        Map<String, Object> row = jdbc.queryForMap(
                "select created_by, created_by_name, impersonated, tenant_id from device_command where id = ?", id);
        assertThat(row.get("created_by_name")).isEqualTo(PLATFORM_ADMIN);
        assertThat(row.get("impersonated")).isEqualTo(true);
        assertThat(((Number) row.get("created_by")).longValue()).isEqualTo(userId(PLATFORM_ADMIN));
        assertThat(((Number) row.get("tenant_id")).longValue()).isEqualTo(tenantId);
    }

    @Test
    void downlinkFailureIs503AndRecordStaysPending() throws Exception {
        TestDevice d = onlineDevice(defaultTenantId());
        FlakyDownlinkConfig.FAIL.set(true);
        issue(admin, d.deviceKey(), OPEN).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("COMMAND_DISPATCH_UNCERTAIN"));
        assertThat(jdbc.queryForList("select status from device_command where device_key = ?", String.class,
                d.deviceKey())).containsExactly("PENDING");
        assertThat(downlinkFor(d.deviceKey())).isEmpty();
    }

    /** 插入成功但提交失败（延迟约束触发器在提交时抛错）：记录回滚，下行流没有条目。 */
    @Test
    void failedCommitWritesNothingToDownlink() throws Exception {
        TestDevice d = onlineDevice(defaultTenantId());
        defineService(d.productKey(), "commitFails", "提交失败", "[]", 10);
        jdbc.execute("create or replace function test_cmd_fail_commit() returns trigger language plpgsql as "
                + "$$ begin raise exception 'test: commit fails'; end $$");
        jdbc.execute("create constraint trigger test_cmd_fail_commit after insert on device_command "
                + "deferrable initially deferred for each row when (new.service = 'commitFails') "
                + "execute function test_cmd_fail_commit()");
        try {
            int status;
            try {
                status = issue(admin, d.deviceKey(), "{\"service\":\"commitFails\"}").andReturn().getResponse().getStatus();
            } catch (Exception e) {
                status = 500; // 未映射的提交异常由 MockMvc 直接抛出
            }
            assertThat(status).isGreaterThanOrEqualTo(500);
        } finally {
            jdbc.execute("drop trigger if exists test_cmd_fail_commit on device_command");
            jdbc.execute("drop function if exists test_cmd_fail_commit()");
        }
        assertThat(commandCount(d.deviceKey())).isZero();
        assertThat(downlinkFor(d.deviceKey())).isEmpty();
    }

    @Test
    void listIsNewestFirstFilterableAndPagedAndScopedToDevice() throws Exception {
        TestDevice d = onlineDevice(defaultTenantId());
        String[] ids = new String[3];
        for (int i = 0; i < 3; i++) {
            ids[i] = JsonPath.read(issue(admin, d.deviceKey(), OPEN).andExpect(status().isAccepted())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id");
        }
        jdbc.update("update device_command set status = 'SUCCEEDED', reply_code = 0 where id = ?", ids[0]);

        mvc.perform(get("/api/v1/devices/{dk}/commands", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[0].id").value(ids[2]))
                .andExpect(jsonPath("$.items[1].id").value(ids[1]))
                .andExpect(jsonPath("$.items[2].id").value(ids[0]))
                .andExpect(jsonPath("$.items[2].replyCode").value(0));
        mvc.perform(get("/api/v1/devices/{dk}/commands?status=PENDING", d.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.items.length()").value(2));
        mvc.perform(get("/api/v1/devices/{dk}/commands?status=DONE", d.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/devices/{dk}/commands?page=2&size=2", d.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.total").value(3)).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(ids[0]));

        mvc.perform(get("/api/v1/devices/{dk}/commands/{id}", d.deviceKey(), ids[1])
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(ids[1]))
                .andExpect(jsonPath("$.serviceName").value("设置阀门"));
        TestDevice other = onlineDevice(defaultTenantId());
        mvc.perform(get("/api/v1/devices/{dk}/commands/{id}", other.deviceKey(), ids[1])
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNotFound());

        // 服务定义删除后历史记录仍可查，serviceName 为 null
        jdbc.update("delete from product_service where identifier = 'setValve' and product_id = "
                + "(select id from product where product_key = ?)", d.productKey());
        mvc.perform(get("/api/v1/devices/{dk}/commands/{id}", d.deviceKey(), ids[1])
                        .header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.serviceName").doesNotExist());
    }

    // 本类刻意用嵌套配置替换下行总线，因此拥有独立的 Spring 上下文；不要把它挪进共享基类。
    /** 把真实的 Redis 下行总线包一层：FAIL 为 true 时 publish 抛异常，模拟写流结果未知。 */
    @TestConfiguration(proxyBeanMethods = false)
    static class FlakyDownlinkConfig {

        static final AtomicBoolean FAIL = new AtomicBoolean();

        @Bean
        @Primary
        DownlinkBus flakyDownlinkBus(StringRedisTemplate redis, DownlinkBusProperties props) {
            RedisDownlinkBus real = new RedisDownlinkBus(redis, props);
            return new DownlinkBus() {
                @Override
                public String publish(DownlinkCommand command) {
                    if (FAIL.get()) {
                        throw new IllegalStateException("test: downlink unavailable");
                    }
                    return real.publish(command);
                }

                @Override
                public void ensureGroup(String group) {
                    real.ensureGroup(group);
                }

                @Override
                public List<DownlinkDelivery> read(String group, String consumer, int count, Duration block) {
                    return real.read(group, consumer, count, block);
                }

                @Override
                public List<DownlinkDelivery> claimStale(String group, String consumer, Duration minIdle, int count) {
                    return real.claimStale(group, consumer, minIdle, count);
                }

                @Override
                public void ack(String group, List<String> ids) {
                    real.ack(group, ids);
                }
            };
        }
    }
}
