package dev.conduit.server.rules.runtime;

import dev.conduit.common.bus.BusLayoutStore;
import dev.conduit.common.bus.BusSlots;
import dev.conduit.common.message.MessageType;
import dev.conduit.server.rules.runtime.builtin.Counter;
import dev.conduit.server.rules.runtime.builtin.DeviceCounterProcessor;
import dev.conduit.server.rules.runtime.builtin.DeviceCounterQuery;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 规则运行时平台接口集成测试（状态、扩容、设备自检计数、权限与健康）。
 * 测试上下文里运行时与布局服务都关闭：布局由本类经 {@link BusLayoutStore} 直接写 Redis，
 * 成员、租约、存档行直接写数据库，以证明接口只依赖数据库与 Redis、任一实例（含未启用运行时的实例）都能回答。
 */
class RulesRuntimeApiIT extends IntegrationTestBase {

    private static final String STATUS = "/api/v1/platform/rules-runtime";
    private static final String SCALE = "/api/v1/platform/bus/layout";

    /** 运行时在测试里关闭，计数查询所需的注册表与查询 bean 由这里手工提供。 */
    @TestConfiguration
    static class Beans {
        @Bean
        DeviceCounterQuery testDeviceCounterQuery(JdbcTemplate jdbc) {
            return new DeviceCounterQuery(jdbc, new ProcessorRegistry(List.of(new DeviceCounterProcessor())));
        }
    }

    @Autowired
    BusLayoutStore store;
    @Autowired
    RulesRuntimeHealthIndicator health;
    @Autowired
    dev.conduit.common.bus.MessageBusProperties busProps;
    @Autowired
    RuleRuntimeProperties runtimeProps;
    @Autowired
    io.micrometer.core.instrument.MeterRegistry meterRegistry;

    String sys;

    @BeforeEach
    void setUp() throws Exception {
        clean();
        store.initIfAbsent(4, false);
        sys = loginAsPlatformAdmin();
    }

    @AfterAll
    static void afterAll(@Autowired JdbcTemplate jdbc,
                         @Autowired org.springframework.data.redis.core.StringRedisTemplate redis) {
        cleanAll(jdbc, redis);
    }

    private void clean() {
        cleanAll(jdbc, redis);
    }

    private static void cleanAll(JdbcTemplate jdbc, org.springframework.data.redis.core.StringRedisTemplate redis) {
        for (String pattern : new String[]{"conduit:bus:layout*", "conduit:stream:up*"}) {
            Set<String> keys = redis.keys(pattern);
            if (keys != null && !keys.isEmpty()) {
                redis.delete(keys);
            }
        }
        for (String table : new String[]{"rule_slot_state", "rule_stream_checkpoint", "rule_stream_lease",
                "rule_runtime_member"}) {
            jdbc.update("delete from " + table);
        }
    }

    private void member(String id, String heartbeat) {
        jdbc.update("insert into rule_runtime_member (instance_id, heartbeat_at, started_at) values (?, "
                + heartbeat + ", now())", id);
    }

    private void lease(long epoch, int index, String owner) {
        jdbc.update("insert into rule_stream_lease (epoch, stream_index, owner, lease_token, lease_until) "
                + "values (?, ?, ?, 1, now() + interval '30 seconds')", epoch, index, owner);
    }

    private void checkpoint(long epoch, int index, long lagMs, long windowMs, long bytes) {
        jdbc.update("insert into rule_stream_checkpoint (epoch, stream_index, resume_id, lag_ms, window_ms, "
                + "state_bytes, updated_at) values (?, ?, '1-0', ?, ?, ?, now())", epoch, index, lagMs, windowMs, bytes);
    }

    private String platformGet(String path) throws Exception {
        return mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer(sys))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private org.springframework.test.web.servlet.ResultActions scale(String body) throws Exception {
        return mvc.perform(post(SCALE).header(HttpHeaders.AUTHORIZATION, bearer(sys))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 四条流都有持有者且积压很小：扩容的前置条件满足。 */
    private void allHeldAndHealthy() {
        member("inst-a", "now()");
        for (int i = 0; i < 4; i++) {
            lease(1, i, "inst-a");
            checkpoint(1, i, 10, 1000, 100);
        }
    }

    @Test
    void statusListsStreamsAndInstances() throws Exception {
        member("inst-a", "now()");
        member("inst-dead", "now() - interval '1 hour'");
        for (int i = 0; i < 4; i++) {
            lease(1, i, "inst-a");
        }
        int slot0Stream = BusSlots.streamOf(0, 4);
        checkpoint(1, slot0Stream, 100, 1000, 500);
        jdbc.update("insert into rule_slot_state (slot, epoch, applied_id, state, updated_at) "
                + "values (0, 1, '1-0', '\\x00', now())");

        mvc.perform(get(STATUS).header(HttpHeaders.AUTHORIZATION, bearer(sys))).andExpect(status().isOk())
                .andExpect(jsonPath("$.layout.epoch").value(1))
                .andExpect(jsonPath("$.layout.streams").value(4))
                .andExpect(jsonPath("$.layout.prevEpoch").doesNotExist())
                .andExpect(jsonPath("$.streams.length()").value(4))
                .andExpect(jsonPath("$.streams[%d].owner".formatted(slot0Stream)).value("inst-a"))
                .andExpect(jsonPath("$.streams[%d].lagMs".formatted(slot0Stream)).value(100))
                .andExpect(jsonPath("$.streams[%d].windowMs".formatted(slot0Stream)).value(1000))
                .andExpect(jsonPath("$.streams[%d].lagRatio".formatted(slot0Stream)).value(0.1))
                .andExpect(jsonPath("$.streams[%d].stateBytes".formatted(slot0Stream)).value(500))
                .andExpect(jsonPath("$.streams[%d].slots".formatted(slot0Stream)).value(1))
                .andExpect(jsonPath("$.streams[%d].checkpointAt".formatted(slot0Stream)).isNumber())
                .andExpect(jsonPath("$.instances.length()").value(1))
                .andExpect(jsonPath("$.instances[0].instanceId").value("inst-a"))
                .andExpect(jsonPath("$.instances[0].heldStreams").value(4));
    }

    @Test
    void scaleDoublesStreams() throws Exception {
        // 没有存活成员：不检查运行时就绪度（旧成员行已过期）
        member("inst-dead", "now() - interval '1 hour'");
        scale("{\"streams\":8}").andExpect(status().isOk())
                .andExpect(jsonPath("$.epoch").value(2))
                .andExpect(jsonPath("$.streams").value(8))
                .andExpect(jsonPath("$.prevEpoch").value(1))
                .andExpect(jsonPath("$.prevStreams").value(4));
        assertThat(store.read().orElseThrow().streams()).isEqualTo(8);
    }

    @Test
    void scaleRejectsNonDouble400() throws Exception {
        for (String body : new String[]{"{\"streams\":5}", "{\"streams\":4}", "{\"streams\":16}", "{\"streams\":0}",
                "{}"}) {
            scale(body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_STREAM_COUNT"));
        }
        assertThat(store.read().orElseThrow().epoch()).isEqualTo(1);
    }

    @Test
    void scaleRejectsAboveThousandAndTwentyFour400() throws Exception {
        clean();
        store.initIfAbsent(1024, false);
        scale("{\"streams\":2048}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_STREAM_COUNT"));
    }

    @Test
    void scaleRejectsWhileSwitching409() throws Exception {
        store.switchTo(8);
        scale("{\"streams\":16}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LAYOUT_SWITCH_IN_PROGRESS"));
    }

    @Test
    void scaleRejectsWhenStreamUnheld409() throws Exception {
        member("inst-a", "now()");
        for (int i = 0; i < 3; i++) {
            lease(1, i, "inst-a");
        }
        scale("{\"streams\":8}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RUNTIME_NOT_READY"));
        assertThat(store.read().orElseThrow().epoch()).isEqualTo(1);
    }

    @Test
    void scaleRejectsWhenLagRatioOver10Percent409() throws Exception {
        allHeldAndHealthy();
        jdbc.update("update rule_stream_checkpoint set lag_ms = 101 where epoch = 1 and stream_index = 2");
        scale("{\"streams\":8}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RUNTIME_NOT_READY"));
        // 恰为 10 % 允许
        jdbc.update("update rule_stream_checkpoint set lag_ms = 100 where epoch = 1 and stream_index = 2");
        scale("{\"streams\":8}").andExpect(status().isOk());
    }

    @Test
    void scaleRejectsWhenHeldStreamCheckpointIsStale409() throws Exception {
        allHeldAndHealthy();
        // 积压为 0 但存档已 61 秒没更新：持有者可能卡住，旧的积压值不可信（按数据库时间判断）
        jdbc.update("update rule_stream_checkpoint set updated_at = now() - interval '61 seconds' "
                + "where epoch = 1 and stream_index = 1");
        scale("{\"streams\":8}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RUNTIME_NOT_READY"));
        jdbc.update("update rule_stream_checkpoint set updated_at = now() - interval '50 seconds' "
                + "where epoch = 1 and stream_index = 1");
        scale("{\"streams\":8}").andExpect(status().isOk());
    }

    @Test
    void scaleRejectsWhenHeldStreamHasNoCheckpoint409() throws Exception {
        allHeldAndHealthy();
        jdbc.update("delete from rule_stream_checkpoint where epoch = 1 and stream_index = 3");
        scale("{\"streams\":8}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RUNTIME_NOT_READY"));
        assertThat(store.read().orElseThrow().epoch()).isEqualTo(1);
    }

    @Test
    void scaleAllowedWhenNoRuntimeMembers() throws Exception {
        scale("{\"streams\":8}").andExpect(status().isOk()).andExpect(jsonPath("$.epoch").value(2));
    }

    @Test
    void tenantAdminGets403() throws Exception {
        String admin = loginAsAdmin();
        mvc.perform(get(STATUS).header(HttpHeaders.AUTHORIZATION, bearer(admin))).andExpect(status().isForbidden());
        mvc.perform(post(SCALE).header(HttpHeaders.AUTHORIZATION, bearer(admin)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"streams\":8}")).andExpect(status().isForbidden());
        mvc.perform(get(STATUS + "/devices/x/counter").header(HttpHeaders.AUTHORIZATION, bearer(admin)))
                .andExpect(status().isForbidden());
        assertThat(store.read().orElseThrow().epoch()).isEqualTo(1);
    }

    @Test
    void counterFoundAndMissing404() throws Exception {
        String dk = "dk-api-counter-1";
        int slot = BusSlots.slotOf(dk);
        ProcessorRegistry registry = new ProcessorRegistry(List.of(new DeviceCounterProcessor()));
        DeviceCounterProcessor p = new DeviceCounterProcessor();
        SlotState state = new SlotState(slot);
        InMemoryEffects fx = new InMemoryEffects();
        Counter c = null;
        for (long ts : new long[]{1000, 2000, 2000}) {
            c = p.onMessage(new DeviceEvent("1-0", 1, "pk", dk, MessageType.PROPERTY, ts, ts, Map.of("a", 1), false),
                    "default", c, fx.create(state, dk, p.id()));
        }
        state.putEntry(dk, DeviceCounterProcessor.ID, "default", new SlotState.Entry(c, 0));
        state.appliedId("5-0");
        jdbc.update("insert into rule_slot_state (slot, epoch, applied_id, state, updated_at) values (?, 1, '5-0', ?, now())",
                slot, SlotStateCodec.encode(state, registry));

        mvc.perform(get(STATUS + "/devices/" + dk + "/counter").header(HttpHeaders.AUTHORIZATION, bearer(sys)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deviceKey").value(dk))
                .andExpect(jsonPath("$.messages").value(3))
                .andExpect(jsonPath("$.rawProperties").value(3))
                .andExpect(jsonPath("$.dedupProperties").value(2))
                .andExpect(jsonPath("$.maxTs").value(2000))
                .andExpect(jsonPath("$.updatedAt").isNumber());
        mvc.perform(get(STATUS + "/devices/dk-api-none/counter").header(HttpHeaders.AUTHORIZATION, bearer(sys)))
                .andExpect(status().isNotFound());
    }

    @Test
    void healthDoesNotAffectOverallStatus() {
        // 有存活成员但流无人持有、积压很大：组件仍报 UP（规则出问题不能让入库实例被摘掉），问题只在明细里
        member("inst-a", "now()");
        checkpoint(1, 0, 900, 1000, 1);
        assertThat(health.health().getStatus()).isEqualTo(Status.UP);
        assertThat(health.health().getDetails()).containsKey("streams");
    }

    /**
     * 存档年龄由 PostgreSQL 的 {@code now() - updated_at} 计算，与应用时钟无关。
     * 注入的应用时钟拨快 10 分钟：若年龄按「应用时钟 - updated_at」计算（旧做法的等价形式），
     * 刚更新（updated_at = now()）的存档会被误报约 600 秒；按数据库时钟则不报。
     * 存档 61 秒前更新时只报一条。
     */
    @Test
    void checkpointAgeAlarmUsesDatabaseClock() {
        lease(1, 0, "inst-a");
        checkpoint(1, 0, 0, 1000, 1);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<StreamAllocator> allocator =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        StreamAllocator a = org.mockito.Mockito.mock(StreamAllocator.class);
        org.mockito.Mockito.when(a.instanceId()).thenReturn("inst-a");
        org.mockito.Mockito.when(allocator.getIfAvailable()).thenReturn(a);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<dev.conduit.server.bus.BusLayoutService> layout =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        // 应用时钟拨快 10 分钟：存档年龄若误用应用时钟，updated_at = now() 也会被判超过 60 秒
        long skew = 600_000L;
        RulesRuntimeService svc = new RulesRuntimeService(store, jdbc, busProps, runtimeProps, meterRegistry, layout,
                allocator, java.time.Duration.ofSeconds(15), () -> System.currentTimeMillis() + skew);

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RulesRuntimeService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            svc.checkAlarms();
            assertThat(appender.list).as("updated_at = now() 不报").noneMatch(e -> e.getFormattedMessage()
                    .contains("no successful checkpoint"));
            jdbc.update("update rule_stream_checkpoint set updated_at = now() - interval '61 seconds' "
                    + "where epoch = 1 and stream_index = 0");
            svc.checkAlarms();
            assertThat(appender.list).filteredOn(e -> e.getFormattedMessage().contains("no successful checkpoint"))
                    .hasSize(1);
        } finally {
            logger.detachAppender(appender);
        }
    }
}
