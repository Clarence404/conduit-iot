package dev.conduit.server.export;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.InfluxClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static dev.conduit.server.support.InfluxTestSupport.DATABASE;
import static dev.conduit.server.support.InfluxTestSupport.awaitCount;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 单设备历史 CSV 导出（V0.6-B spec 4.4，InfluxDB 3 + PostgreSQL + Redis，enforce 授权模式，历史行数上限注入为 25）：
 * 原始宽表的缺测空单元格与 0 值、只输出所请求测点有值的时刻、多段游标、聚合空桶照常输出、行数上限、参数 400、
 * 权限码 telemetry.history.read（集合入口 403、设备范围外与不存在 404）。
 * <p>每个测试用独立租户：项目 P（站点 S1、S2），产品下设备 a（S1）、b（S2）；测点标识每次随机，避免与共用 property 表中其他测试的列类型冲突。
 */
@SpringBootTest(properties = {"conduit.authorization.mode=enforce", "conduit.export.max-history-rows=25"})
class HistoryExportIT extends IntegrationTestBase {

    private static final ZoneId UTC = ZoneId.of("UTC");

    @Autowired
    InfluxClient client;

    @Autowired
    HistoryExporter exporter;

    private long tenant;
    private String admin;
    private String productKey;
    private String project;
    private String s1;
    private String pac;
    private String cnt;
    private String st;
    private String on;
    private String other;
    private String note;
    private final long now = System.currentTimeMillis();

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("hx-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        // 首次访问使旧租户管理员被接管为兼容 OWNER（与其他 enforce 测试相同）
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '历史导出产品')", tenant, productKey);
        pac = unique("pac");
        cnt = unique("cnt");
        st = unique("st");
        on = unique("on");
        other = unique("oth");
        note = unique("note");
        insertProperty(productKey, pac, "交流功率", "DOUBLE", "kW", null, null, 2, null);
        insertProperty(productKey, cnt, "计数", "INT", null, null, null, null, null);
        insertProperty(productKey, st, "运行状态", "ENUM", null, null, null, null,
                "[{\"value\":0,\"label\":\"停机\"},{\"value\":1,\"label\":\"运行\"}]");
        insertProperty(productKey, on, "开关", "BOOL", null, null, null, null, null);
        insertProperty(productKey, note, "备注", "TEXT", null, null, null, null, null);
        project = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '历史项目') returning id",
                Long.class, tenant, project);
        s1 = unique("s");
        device(site(projectId, s1, "一号站"), "a");
        device(site(projectId, unique("s"), "二号站"), "b");
    }

    @AfterEach
    void cleanUp() {
        exporter.segmentRows = HistoryExporter.SEGMENT;
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from product_property where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private long site(long projectId, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, projectId, code, name);
    }

    private void device(long site, String label) {
        jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, ?, ?, ?, repeat('0', 64), repeat('0', 32), 'ENABLED' from product where product_key = ?",
                tenant, site, key(label), "设备 " + label, productKey);
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    private String line(String label, String fields, long ts) {
        return "property,tenant_id=" + tenant + ",product_key=" + productKey + ",device_key=" + key(label) + " " + fields
                + " " + ts;
    }

    private void write(List<String> lines) {
        assertThat(client.writeLines(DATABASE, lines)).isEmpty();
    }

    private MockHttpServletResponse export(String token, String query) throws Exception {
        return mvc.perform(get("/api/v1/telemetry/history/export?" + query).header(HttpHeaders.AUTHORIZATION, token))
                .andReturn().getResponse();
    }

    private static List<String> lines(MockHttpServletResponse r) {
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getContentType()).isEqualTo("text/csv;charset=UTF-8");
        byte[] body = r.getContentAsByteArray();
        assertThat(body[0]).isEqualTo((byte) 0xEF);
        String text = new String(body, 3, body.length - 3, StandardCharsets.UTF_8);
        assertThat(text).endsWith("\r\n");
        return List.of(text.split("\r\n"));
    }

    private static String code(MockHttpServletResponse r) throws Exception {
        return JsonPath.read(r.getContentAsString(StandardCharsets.UTF_8), "$.code");
    }

    private static String t(long ms) {
        return ExportSupport.time(ms, UTC);
    }

    @Test
    void rawExportLeavesMissingCellsEmpty() throws Exception {
        long t0 = Math.floorDiv(now - 30 * 60_000, 1_000) * 1_000;
        write(List.of(
                line("a", pac + "=0.0", t0),
                line("a", cnt + "=5i", t0 + 1_000),
                line("a", pac + "=1.5," + cnt + "=0i", t0 + 2_000),
                line("a", st + "=1i", t0 + 3_000),
                line("a", on + "=false", t0 + 4_000),
                line("a", pac + "=9.0", t0 + 60_000)));            // to 不含
        awaitCount(client, key("a"), pac, 3);
        awaitCount(client, key("a"), on, 1);
        exporter.segmentRows = 2;   // 5 行分 3 段，覆盖游标续读

        MockHttpServletResponse r = export(admin, "deviceKey=" + key("a") + "&properties=" + pac + "," + cnt + "," + st
                + "," + on + "&from=" + t0 + "&to=" + (t0 + 60_000) + "&tz=UTC");

        assertThat(r.getHeader("Content-Disposition")).startsWith("attachment; filename*=UTF-8''")
                .contains(key("a"));
        assertThat(lines(r)).containsExactly(
                "时间,交流功率[" + pac + "](kW),计数[" + cnt + "],运行状态[" + st + "],运行状态[" + st + "] 名称,开关[" + on + "]",
                t(t0) + ",0,,,,",
                t(t0 + 1_000) + ",,5,,,",
                t(t0 + 2_000) + ",1.5,0,,,",
                t(t0 + 3_000) + ",,,1,运行,",
                t(t0 + 4_000) + ",,,,,false");
    }

    @Test
    void rawSkipsTimesWithOnlyOtherProperties() throws Exception {
        long t0 = Math.floorDiv(now - 20 * 60_000, 1_000) * 1_000;
        write(List.of(line("a", pac + "=1.0", t0), line("a", other + "=2.0", t0 + 1_000)));
        awaitCount(client, key("a"), other, 1);

        List<String> rows = lines(export(admin, "deviceKey=" + key("a") + "&properties=" + pac + "&from=" + t0
                + "&to=" + (t0 + 60_000) + "&tz=Asia/Shanghai"));

        assertThat(rows).containsExactly("时间,交流功率[" + pac + "](kW)",
                ExportSupport.time(t0, ZoneId.of("Asia/Shanghai")) + ",1");
    }

    @Test
    void aggregateEmitsEmptyBuckets() throws Exception {
        long from = Math.floorDiv(now - 3 * 3_600_000, 3_600_000) * 3_600_000;
        List<String> data = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            data.add(line("a", pac + "=" + i + ".0," + st + "=" + (i % 2) + "i", from + i * 60_000L));
        }
        write(data);
        awaitCount(client, key("a"), pac, 10);

        List<String> rows = lines(export(admin, "deviceKey=" + key("a") + "&properties=" + pac + "," + st + "&from="
                + from + "&to=" + (from + 3_600_000) + "&bucket=5m&tz=UTC"));

        assertThat(rows).hasSize(13);
        assertThat(rows.get(0)).isEqualTo("时间,交流功率[" + pac + "](kW) 平均,交流功率[" + pac + "](kW) 最小,交流功率["
                + pac + "](kW) 最大,运行状态[" + st + "],运行状态[" + st + "] 名称");
        assertThat(rows.get(1)).isEqualTo(t(from) + ",2,0,4,0,停机");
        assertThat(rows.get(2)).isEqualTo(t(from + 300_000) + ",7,5,9,1,运行");
        for (int i = 3; i <= 12; i++) {
            assertThat(rows.get(i)).as("empty bucket %d", i).isEqualTo(t(from + (i - 1) * 300_000L) + ",,,,,");
        }
    }

    @Test
    void tooLarge() throws Exception {
        long t0 = Math.floorDiv(now - 50 * 60_000, 60_000) * 60_000;   // 分钟边界：1 小时恰好 60 个 1 分钟桶
        List<String> data = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            data.add(line("a", cnt + "=" + i + "i", t0 + i * 1_000L));
        }
        write(data);
        awaitCount(client, key("a"), cnt, 30);

        MockHttpServletResponse raw = export(admin, "deviceKey=" + key("a") + "&properties=" + cnt + "&from=" + t0
                + "&to=" + (t0 + 60_000));
        assertThat(raw.getStatus()).isEqualTo(400);
        assertThat(raw.getHeader("Content-Disposition")).isNull();
        assertThat(code(raw)).isEqualTo("EXPORT_TOO_LARGE");
        String body = raw.getContentAsString(StandardCharsets.UTF_8);
        assertThat(JsonPath.<Integer>read(body, "$.total")).isEqualTo(30);
        assertThat(JsonPath.<Integer>read(body, "$.limit")).isEqualTo(25);

        // 聚合按桶数预判（from 在桶边界）：1 小时 1 分钟桶 = 60 行；起点不在边界时多一个首桶（见 HistoryExportTest）
        MockHttpServletResponse agg = export(admin, "deviceKey=" + key("a") + "&properties=" + cnt + "&from=" + t0
                + "&to=" + (t0 + 3_600_000) + "&bucket=1m");
        assertThat(agg.getStatus()).isEqualTo(400);
        assertThat(code(agg)).isEqualTo("EXPORT_TOO_LARGE");
        assertThat(JsonPath.<Integer>read(agg.getContentAsString(StandardCharsets.UTF_8), "$.total")).isEqualTo(60);

        // 缩小范围后照常导出
        assertThat(lines(export(admin, "deviceKey=" + key("a") + "&properties=" + cnt + "&from=" + t0
                + "&to=" + (t0 + 60_000) + "&bucket=5m"))).hasSize(2);
    }

    @Test
    void invalidBucket400() throws Exception {
        MockHttpServletResponse r = export(admin, "deviceKey=" + key("a") + "&properties=" + pac + "&from=" + (now - 3_600_000)
                + "&to=" + now + "&bucket=2m");
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(code(r)).isEqualTo("INVALID_BUCKET");
        assertThat(code(export(admin, "deviceKey=" + key("a") + "&properties=" + pac + "&from=" + (now - 3_600_000)
                + "&to=" + now + "&tz=Mars/Base"))).isEqualTo("INVALID_TIMEZONE");
    }

    /** 不合法的时区：英文 detail 带原始输入（国际化 A）；中文与迁移前逐字相同。 */
    @Test
    void invalidTimezoneEnglish() throws Exception {
        String query = "deviceKey=" + key("a") + "&properties=" + pac + "&from=" + (now - 3_600_000) + "&to=" + now
                + "&tz=Mars/X";
        MockHttpServletResponse en = mvc.perform(get("/api/v1/telemetry/history/export?" + query)
                        .header(HttpHeaders.AUTHORIZATION, admin).header(HttpHeaders.ACCEPT_LANGUAGE, "en"))
                .andReturn().getResponse();
        assertThat(en.getStatus()).isEqualTo(400);
        assertThat(code(en)).isEqualTo("INVALID_TIMEZONE");
        assertThat(JsonPath.<String>read(en.getContentAsString(StandardCharsets.UTF_8), "$.detail"))
                .isEqualTo("Invalid time zone: Mars/X");
        MockHttpServletResponse zh = export(admin, query);
        assertThat(JsonPath.<String>read(zh.getContentAsString(StandardCharsets.UTF_8), "$.detail"))
                .isEqualTo("时区不合法: Mars/X");
    }

    @Test
    void missingFromTo400() throws Exception {
        String base = "deviceKey=" + key("a") + "&properties=" + pac;
        assertThat(export(admin, base).getStatus()).isEqualTo(400);
        assertThat(export(admin, base + "&from=" + (now - 3_600_000)).getStatus()).isEqualTo(400);
        assertThat(export(admin, base + "&to=" + now).getStatus()).isEqualTo(400);
        assertThat(export(admin, "properties=" + pac + "&from=" + (now - 3_600_000) + "&to=" + now).getStatus())
                .as("deviceKey required").isEqualTo(400);
        assertThat(export(admin, "deviceKey=" + key("a") + "&from=" + (now - 3_600_000) + "&to=" + now).getStatus())
                .as("properties required").isEqualTo(400);
        assertThat(export(admin, base + "&from=" + (now - 31L * 86_400_000) + "&to=" + now).getStatus())
                .as("span over 30 days").isEqualTo(400);
        assertThat(export(admin, base + "&from=" + (now - 30_000) + "&to=" + now).getStatus())
                .as("span under 1 minute").isEqualTo(400);
        // 文本测点与历史查询同样 400
        MockHttpServletResponse text = export(admin, "deviceKey=" + key("a") + "&properties=" + note + "&from="
                + (now - 3_600_000) + "&to=" + now);
        assertThat(text.getStatus()).isEqualTo(400);
        assertThat(JsonPath.<String>read(text.getContentAsString(StandardCharsets.UTF_8), "$.detail"))
                .contains("文本测点不支持历史曲线");
    }

    @Test
    void deviceNotFound404() throws Exception {
        assertThat(export(admin, "deviceKey=" + key("nobody") + "&properties=" + pac + "&from=" + (now - 3_600_000)
                + "&to=" + now).getStatus()).isEqualTo(404);
    }

    @Test
    void permissionIsTelemetryHistoryRead() throws Exception {
        String range = "&properties=" + pac + "&from=" + (now - 3_600_000) + "&to=" + now;
        // 站点只读成员（有 telemetry.history.read）：本站点设备导出，范围外设备与不存在同样 404
        String viewer = member("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(project, s1));
        assertThat(lines(export(viewer, "deviceKey=" + key("a") + range))).containsExactly("时间,交流功率[" + pac + "](kW)");
        assertThat(export(viewer, "deviceKey=" + key("b") + range).getStatus()).isEqualTo(404);

        // 只有 device.read 的自定义角色：导出是集合入口 403；历史查询是设备子资源 404（与历史查询的权限码一致）
        String roleKey = "CUSTOM_" + unique("DEVREAD").toUpperCase();
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"roleKey":"%s","name":"只读设备","scopeMask":"PROJECT","status":"ACTIVE",
                         "permissions":["device.read"]}
                        """.formatted(roleKey))).andExpect(status().isOk());
        String deviceOnly = member("[{\"roleKey\":\"%s\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]"
                .formatted(roleKey, project));
        assertThat(export(deviceOnly, "deviceKey=" + key("a") + range).getStatus()).isEqualTo(403);
        assertThat(mvc.perform(get("/api/v1/devices/{dk}/history", key("a")).param("properties", pac)
                .header(HttpHeaders.AUTHORIZATION, deviceOnly)).andReturn().getResponse().getStatus()).isEqualTo(404);
        mvc.perform(get("/api/v1/devices/{dk}", key("a")).header(HttpHeaders.AUTHORIZATION, deviceOnly))
                .andExpect(status().isOk());
    }

    private String member(String bindingsJson) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }
}
