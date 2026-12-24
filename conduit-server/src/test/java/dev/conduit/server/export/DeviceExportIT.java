package dev.conduit.server.export;

import dev.conduit.server.web.TestErrorMessages;
import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.device.DeviceExportRow;
import dev.conduit.server.device.DeviceService.ExportIds;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 设备 CSV 导出（V0.6-B spec 4.2，shadow 授权模式）：列头与各列取值、与列表同一筛选（行数 = 列表 total）、
 * Key 恰好为 {@code export} 的设备不受导出路径影响、Redis 不可用时的部分列与 503。
 * <p>每个测试用独立租户：项目 P（站点 S1、S2），S1 下资产 X；网关产品下网关 gw（S1），普通产品下设备 a（S1、资产 X、经 gw）、
 * b（S1，停用）、c（S2）。
 */
class DeviceExportIT extends IntegrationTestBase {

    static final String HEADER = "deviceKey,名称,产品,产品Key,状态,在线,接入方式,网关Key,项目,站点,资产,固件版本,最近上报,创建时间";

    @MockitoSpyBean
    PresenceStore presence;

    @Autowired
    LatestValueStore latest;

    @Autowired
    DeviceExporter exporter;

    private long tenant;
    private String admin;
    private String productKey;
    private String s1;
    private String s2;
    private final List<String> keys = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("de-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '导出电表')", tenant, productKey);
        String gwProduct = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name, node_type) values (?, ?, '导出网关', 'GATEWAY')",
                tenant, gwProduct);
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '导出项目') "
                + "returning id", Long.class, tenant, unique("p"));
        s1 = unique("s");
        s2 = unique("s");
        long s1Id = site(projectId, s1, "一号站");
        long s2Id = site(projectId, s2, "二号站");
        long assetX = jdbc.queryForObject("insert into asset (tenant_id, site_id, code, name) values (?, ?, ?, '一号变压器') "
                + "returning id", Long.class, tenant, s1Id, unique("a"));
        long gw = device(gwProduct, s1Id, null, "gw", "ENABLED", null);
        device(productKey, s1Id, assetX, "a", "ENABLED", gw);
        device(productKey, s1Id, null, "b", "DISABLED", null);
        device(productKey, s2Id, null, "c", "ENABLED", null);
        jdbc.update("update device set firmware_version = '1.1.0' where device_key = ?", key("a"));
        presence.apply(key("a"), true, System.currentTimeMillis(), "10.0.0.1", PresenceStore.viaGateway(key("gw")));
        latest.update(key("a"), 1_765_848_600_000L, Map.of("v", 1.0));
    }

    @AfterEach
    void cleanUp() {
        for (String k : keys) {
            redis.delete(PresenceStore.key(k));
            redis.delete(LatestValueStore.key(k));
        }
        jdbc.update("update device set gateway_device_id = null where tenant_id = ?", tenant);
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from asset where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private long site(long project, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, project, code, name);
    }

    private long device(String product, long site, Long asset, String label, String status, Long gateway) {
        keys.add(key(label));
        return jdbc.queryForObject("insert into device (tenant_id, product_id, site_id, asset_id, device_key, name, "
                        + "secret_hash, secret_salt, status, gateway_device_id) select ?, id, ?, ?, ?, ?, repeat('0', 64), "
                        + "repeat('0', 32), ?, ? from product where product_key = ? returning id",
                Long.class, tenant, site, asset, key(label), "设备 " + label, status, gateway, product);
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    private MockHttpServletResponse export(String query) throws Exception {
        return mvc.perform(get("/api/v1/device-exports" + query).header(HttpHeaders.AUTHORIZATION, admin))
                .andReturn().getResponse();
    }

    private static List<String> lines(MockHttpServletResponse r) {
        assertThat(r.getStatus()).isEqualTo(200);
        byte[] body = r.getContentAsByteArray();
        assertThat(Arrays.copyOf(body, 3)).containsExactly(0xEF, 0xBB, 0xBF);
        String text = new String(body, 3, body.length - 3, StandardCharsets.UTF_8);
        return List.of(text.split("\r\n"));
    }

    private long listTotal(String query) throws Exception {
        String body = mvc.perform(get("/api/v1/devices" + query).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return ((Number) JsonPath.read(body, "$.total")).longValue();
    }

    private static String row(List<String> lines, String deviceKey) {
        return lines.stream().filter(l -> l.startsWith(deviceKey + ",")).findFirst().orElseThrow();
    }

    @Test
    void columnsAndValues() throws Exception {
        MockHttpServletResponse r = export("?productKey=" + productKey + "&sort=name&tz=Asia/Shanghai");
        assertThat(r.getHeader("Content-Disposition")).startsWith("attachment; filename*=UTF-8''%E8%AE%BE%E5%A4%87-");
        assertThat(r.getHeader("X-Conduit-Partial")).isNull();
        List<String> lines = lines(r);
        assertThat(lines.getFirst()).isEqualTo(HEADER);
        // 按名称升序：设备 a、b、c
        assertThat(lines.subList(1, lines.size()).stream().map(l -> l.split(",")[0]).toList())
                .containsExactly(key("a"), key("b"), key("c"));
        String[] a = row(lines, key("a")).split(",", -1);
        assertThat(Arrays.copyOf(a, 13)).containsExactly(key("a"), "设备 a", "导出电表", productKey, "启用", "在线", "经网关",
                key("gw"), "导出项目", "一号站", "一号变压器", "1.1.0", "2025-12-16T09:30:00+08:00");
        assertThat(a[13]).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?\\+08:00");
        String[] b = row(lines, key("b")).split(",", -1);
        assertThat(Arrays.copyOf(b, 13)).containsExactly(key("b"), "设备 b", "导出电表", productKey, "停用", "离线", "直连",
                "", "导出项目", "一号站", "", "", "");
    }

    @Test
    void rowsEqualListTotalForSameFilters() throws Exception {
        for (String q : List.of("?siteCode=" + s1, "?siteCode=" + s2, "?status=DISABLED", "?access=GATEWAY",
                "?online=true", "?reported=NEVER", "?keyword=" + key("c"))) {
            assertThat(lines(export(q))).as(q).hasSize(1 + (int) listTotal(q));
        }
        assertThat(lines(export("?online=true"))).hasSize(2);
        assertThat(lines(export("?siteCode=" + s1))).hasSize(4);
    }

    @Test
    void invalidParametersAreRejectedAsJson() throws Exception {
        MockHttpServletResponse tz = export("?tz=nowhere");
        assertThat(tz.getStatus()).isEqualTo(400);
        assertThat(JsonPath.<String>read(tz.getContentAsString(), "$.code")).isEqualTo("INVALID_TIMEZONE");
        assertThat(export("?status=BOGUS").getStatus()).isEqualTo(400);
        assertThat(export("?siteCode=no-such-site").getStatus()).isEqualTo(400);
    }

    @Test
    void deviceKeyExportStillResolves() throws Exception {
        keys.add("export");
        jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, (select id from site where tenant_id = ? and is_default), 'export', 'Key 为 export 的设备', "
                        + "repeat('0', 64), repeat('0', 32), 'ENABLED' from product where product_key = ?",
                tenant, tenant, productKey);
        mvc.perform(get("/api/v1/devices/export").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.deviceKey").value("export"))
                .andExpect(jsonPath("$.name").value("Key 为 export 的设备"));
        assertThat(lines(export("?keyword=export"))).anyMatch(l -> l.startsWith("export,"));
    }

    @Test
    void redisDownLeavesPresenceColumnsEmptyUnlessFiltered() throws Exception {
        doThrow(new RedisConnectionFailureException("redis down")).when(presence).getAll(anyList());
        MockHttpServletResponse r = export("?siteCode=" + s1);
        assertThat(r.getHeader("X-Conduit-Partial")).isEqualTo("presence");
        List<String> lines = lines(r);
        assertThat(lines).hasSize(4);
        String[] a = row(lines, key("a")).split(",", -1);
        assertThat(a[5]).isEmpty();
        assertThat(a[12]).isEmpty();
        assertThat(a[6]).isEqualTo("经网关");

        mvc.perform(get("/api/v1/device-exports").param("online", "true").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isServiceUnavailable());
    }

    /** 报表复用的写行层（V0.6-C spec 3.2、3.4）一次写出的结果。 */
    private record Written(long rows, List<String> lines, List<String> keys, List<DeviceExporter.PresenceBatch> presence) {
    }

    private Written writeRows(DeviceExporter.PresenceMode mode) {
        List<Long> ids = jdbc.queryForList("select id from device where tenant_id = ? order by id", Long.class, tenant);
        StringWriter out = new StringWriter();
        List<String> seenKeys = new ArrayList<>();
        List<DeviceExporter.PresenceBatch> seenPresence = new ArrayList<>();
        long rows = TenantContext.callAs(tenant, () -> {
            try {
                return exporter.writeRows(new ExportIds(ids.size(), ids), ZoneId.of("Asia/Shanghai"),
                        new CsvWriter(out), mode, (DeviceExportRow d, DeviceExporter.PresenceBatch p) -> {
                            seenKeys.add(d.getDeviceKey());
                            seenPresence.add(p);
                        }, TestErrorMessages.zh());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        return new Written(rows, List.of(out.toString().split("\r\n")), seenKeys, seenPresence);
    }

    /**
     * READ_OR_SKIP：每 2 台一批，第一批读 Redis 成功、第二批起抛错 → 两批行数完整，第二批 listener 收到 null、
     * 在线与最近上报两列为空；SKIP 不读 Redis、全部为 null。
     */
    @Test
    void writeRowsReadOrSkipAfterRedisFailure() {
        exporter.chunkSize = 2;
        try {
            doCallRealMethod().doThrow(new RedisConnectionFailureException("redis down")).when(presence).getAll(anyList());
            Written w = writeRows(DeviceExporter.PresenceMode.READ_OR_SKIP);
            assertThat(w.lines().getFirst()).isEqualTo(HEADER);
            assertThat(w.rows()).isEqualTo(4).isEqualTo(w.keys().size()).isEqualTo(w.lines().size() - 1);
            assertThat(w.keys()).containsExactly(key("gw"), key("a"), key("b"), key("c"));
            assertThat(w.presence().get(0)).isNotNull();
            assertThat(w.presence().get(1)).isNotNull();
            assertThat(w.presence().get(2)).isNull();
            assertThat(w.presence().get(3)).isNull();
            assertThat(row(w.lines(), key("a")).split(",", -1)[5]).isEqualTo("在线");
            assertThat(row(w.lines(), key("gw")).split(",", -1)[5]).isEqualTo("离线");
            for (String label : List.of("b", "c")) {
                String[] r = row(w.lines(), key(label)).split(",", -1);
                assertThat(r[5]).as(label).isEmpty();
                assertThat(r[12]).as(label).isEmpty();
            }

            Written skip = writeRows(DeviceExporter.PresenceMode.SKIP);
            assertThat(skip.rows()).isEqualTo(4);
            assertThat(skip.presence()).containsOnlyNulls();
        } finally {
            exporter.chunkSize = DeviceExporter.CHUNK;
        }
    }
}
