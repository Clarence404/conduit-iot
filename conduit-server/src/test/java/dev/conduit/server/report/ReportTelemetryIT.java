package dev.conduit.server.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.export.ExportSupport;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import dev.conduit.server.report.ReportTestSupport.MutableClock;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.HistoryService;
import dev.conduit.server.telemetry.InfluxClient;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.mockito.stubbing.Answer;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dev.conduit.server.report.ReportTestSupport.content;
import static dev.conduit.server.report.ReportTestSupport.finished;
import static dev.conduit.server.report.ReportTestSupport.lines;
import static dev.conduit.server.report.ReportTestSupport.runUntil;
import static dev.conduit.server.support.InfluxTestSupport.DATABASE;
import static dev.conduit.server.support.InfluxTestSupport.awaitCount;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

/**
 * 遥测报表（V0.6-C spec 3.3，InfluxDB 3 + PostgreSQL，shadow 授权模式）：日报按本地小时、周报按本地日（加权平均）输出周期内
 * 每个桶每台设备一行，空桶为空单元格而不是 0；夏令时切换日 23 / 25 行；查不到的设备列入摘要；已删除的测点整列为空；
 * InfluxDB 400 记 QUERY_ERROR、503 退避重试。
 * <p>写入的点都在「昨天 / 上周」（InfluxDB 保留期 30 天外的点查不到）；测点标识每个测试随机，避免与共用 property 表中其他测试的列类型冲突。
 */
class ReportTelemetryIT extends IntegrationTestBase {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");

    @Autowired
    ReportGenerationWorker worker;
    @Autowired
    InfluxClient client;
    @Autowired
    ObjectMapper json;
    @Autowired
    Clock systemClock;
    @MockitoSpyBean
    HistoryService history;

    private long tenant;
    private long ownerId;
    private String productKey;
    private String pac;
    private String on;
    private final List<String> keys = new ArrayList<>();

    @BeforeEach
    void setUp() {
        worker.clock = new MutableClock();
        tenant = createTenant("rt-");
        ownerId = userId(createUser(tenant, Roles.TENANT_ADMIN, false));
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '逆变器')", tenant, productKey);
        pac = unique("pac");
        on = unique("on");
        insertProperty(productKey, pac, "交流功率", "DOUBLE", "kW", null, null, 2, null);
        insertProperty(productKey, on, "开关", "BOOL", null, null, null, null, null);
        long siteId = jdbc.queryForObject("select id from site where tenant_id = ? and is_default", Long.class, tenant);
        keys.clear();
        for (int i = 0; i < 3; i++) {
            String key = "t" + tenant + "-k" + i;
            jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, "
                    + "status) select ?, id, ?, ?, ?, repeat('0', 64), repeat('0', 32), 'ENABLED' from product "
                    + "where product_key = ?", tenant, siteId, key, "逆变器" + i, productKey);
            keys.add(key);
        }
    }

    @AfterEach
    void restore() {
        worker.clock = systemClock;
    }

    private void write(String key, String fields, Instant ts) {
        assertThat(client.writeLines(DATABASE, List.of("property,tenant_id=" + tenant + ",product_key=" + productKey
                + ",device_key=" + key + " " + fields + " " + ts.toEpochMilli()))).isEmpty();
    }

    private String params(List<String> deviceKeys, List<String> properties) throws Exception {
        return json.writeValueAsString(Map.of("productKey", productKey, "deviceKeys", deviceKeys,
                "properties", properties));
    }

    private Map<String, Object> generate(ReportFrequency frequency, String timezone, String params, Instant start,
                                         Instant end, String label) throws Exception {
        long s = ReportTestSupport.schedule(jdbc, tenant, unique("遥测报表"), ReportType.TELEMETRY, params, null, null,
                ownerId, false);
        ReportDefinition def = new ReportDefinition("遥测报表", ReportType.TELEMETRY, json.readTree(params),
                ScopeSnapshot.tenant(), timezone, frequency);
        long r = ReportTestSupport.run(jdbc, json, tenant, s, def, start, end, label,
                Instant.parse("2000-01-01T00:00:00Z"), 0);
        return runUntil(worker, jdbc, r, finished().or(x -> ((Number) x.get("attempts")).intValue() > 0));
    }

    private static Instant yesterday() {
        return LocalDate.now(SHANGHAI).minusDays(1).atStartOfDay(SHANGHAI).toInstant();
    }

    private String header(String... props) {
        return "时间,设备Key,设备名," + String.join(",", props);
    }

    private String pacColumns() {
        String t = "交流功率[" + pac + "](kW)";
        return t + " 平均," + t + " 最小," + t + " 最大";
    }

    /** 日报 24 行 / 设备；空小时各测点列为空字符串而不是 0，0 值写 0；摘要「有数据 X 桶 / 共 24 桶，空桶 Z」。 */
    @Test
    void dailyEmptyHoursAreEmptyCells() throws Exception {
        Instant start = yesterday();
        String k0 = keys.get(0);
        write(k0, pac + "=0.0", start.plusSeconds(3600 + 600));
        write(k0, pac + "=2.0", start.plusSeconds(2 * 3600 + 60));
        write(k0, pac + "=4.0", start.plusSeconds(2 * 3600 + 120));
        write(k0, on + "=true", start.plusSeconds(3 * 3600 + 60));
        awaitCount(client, k0, pac, 3);
        awaitCount(client, k0, on, 1);

        Map<String, Object> row = generate(ReportFrequency.DAILY, "Asia/Shanghai", params(List.of(k0), List.of(pac, on)),
                start, start.plus(Duration.ofDays(1)), LocalDate.ofInstant(start, SHANGHAI).toString());

        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("row_count")).isEqualTo(24);
        List<String> lines = lines(content(jdbc, ((Number) row.get("id")).longValue()));
        assertThat(lines).hasSize(25);
        assertThat(lines.get(0)).isEqualTo(header(pacColumns(), "开关[" + on + "]"));
        String lead = "," + k0 + ",逆变器0,";
        assertThat(lines.get(1)).isEqualTo(ExportSupport.time(start.toEpochMilli(), SHANGHAI) + lead + ",,,");
        assertThat(lines.get(2)).isEqualTo(ExportSupport.time(start.plusSeconds(3600).toEpochMilli(), SHANGHAI)
                + lead + "0,0,0,");
        assertThat(lines.get(3)).endsWith(lead + "3,2,4,");
        assertThat(lines.get(4)).endsWith(lead + ",,,true");
        assertThat(lines.get(24)).isEqualTo(ExportSupport.time(start.plusSeconds(23 * 3600).toEpochMilli(), SHANGHAI)
                + lead + ",,,");
        assertThat((String) row.get("summary")).isEqualTo("逆变器0（" + k0 + "）：有数据 3 桶 / 共 24 桶，空桶 21");
    }

    /** Europe/Berlin 夏令时开始日 23 行、结束日 25 行（每台设备）。 */
    @Test
    void berlinDailyHas23And25Rows() throws Exception {
        String params = params(List.of(keys.get(0), keys.get(1)), List.of(pac));
        for (Object[] c : new Object[][]{{LocalDate.of(2026, 3, 29), 23}, {LocalDate.of(2026, 10, 25), 25}}) {
            LocalDate day = (LocalDate) c[0];
            int hours = (int) c[1];
            Instant start = day.atStartOfDay(BERLIN).toInstant();
            Instant end = day.plusDays(1).atStartOfDay(BERLIN).toInstant();
            Map<String, Object> row = generate(ReportFrequency.DAILY, "Europe/Berlin", params, start, end, day.toString());

            assertThat(row.get("state")).isEqualTo("READY");
            assertThat(row.get("row_count")).as("%s", day).isEqualTo(hours * 2);
            List<String> lines = lines(content(jdbc, ((Number) row.get("id")).longValue()));
            assertThat(lines).hasSize(hours * 2 + 1);
            String midnight = ExportSupport.time(start.toEpochMilli(), BERLIN);
            assertThat(lines.get(1)).startsWith(midnight + "," + keys.get(0) + ",");
            assertThat(lines.get(hours)).startsWith(ExportSupport.time(end.minusSeconds(3600).toEpochMilli(), BERLIN)
                    + "," + keys.get(0) + ",");
            assertThat(lines.get(hours + 1)).startsWith(midnight + "," + keys.get(1) + ",");
        }
    }

    /** 周报每台设备 7 行（本地日），日平均为加权平均：一小时 1、2、3，另一小时 10 → 平均 4（不是 6）。 */
    @Test
    void weeklyLocalDaysWeighted() throws Exception {
        LocalDate monday = LocalDate.now(SHANGHAI).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1);
        Instant start = monday.atStartOfDay(SHANGHAI).toInstant();
        Instant end = monday.plusDays(7).atStartOfDay(SHANGHAI).toInstant();
        Instant tuesday = monday.plusDays(1).atStartOfDay(SHANGHAI).toInstant();
        String k0 = keys.get(0);
        write(k0, pac + "=1.0", tuesday.plusSeconds(3600 + 60));
        write(k0, pac + "=2.0", tuesday.plusSeconds(3600 + 120));
        write(k0, pac + "=3.0", tuesday.plusSeconds(3600 + 180));
        write(k0, pac + "=10.0", tuesday.plusSeconds(5 * 3600 + 60));
        awaitCount(client, k0, pac, 4);

        Map<String, Object> row = generate(ReportFrequency.WEEKLY, "Asia/Shanghai", params(List.of(k0), List.of(pac)),
                start, end, monday + "~" + monday.plusDays(6));

        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("row_count")).isEqualTo(7);
        List<String> lines = lines(content(jdbc, ((Number) row.get("id")).longValue()));
        assertThat(lines).hasSize(8);
        String lead = "," + k0 + ",逆变器0,";
        assertThat(lines.get(1)).isEqualTo(monday + "T00:00:00+08:00" + lead + ",,");
        assertThat(lines.get(2)).isEqualTo(monday.plusDays(1) + "T00:00:00+08:00" + lead + "4,1,10");
        assertThat(lines.get(7)).isEqualTo(monday.plusDays(6) + "T00:00:00+08:00" + lead + ",,");
        assertThat((String) row.get("summary")).contains("有数据 1 桶 / 共 7 桶，空桶 6");
    }

    /** 删除一台、另一台换了产品：跳过并在摘要列出；全部查不到时只有表头。 */
    @Test
    void missingDevicesListed() throws Exception {
        String k0 = keys.get(0);
        String k1 = keys.get(1);
        String k2 = keys.get(2);
        String otherProduct = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '其他产品')", tenant, otherProduct);
        jdbc.update("delete from device where device_key = ?", k1);
        jdbc.update("update device set product_id = (select id from product where product_key = ?) where device_key = ?",
                otherProduct, k2);
        Instant start = yesterday();

        Map<String, Object> row = generate(ReportFrequency.DAILY, "Asia/Shanghai",
                params(List.of(k0, k1, k2), List.of(pac)), start, start.plus(Duration.ofDays(1)), "d1");
        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("row_count")).isEqualTo(24);
        assertThat((String) row.get("summary")).contains("2 台设备无权查看或已删除：" + k1 + "、" + k2);

        Map<String, Object> none = generate(ReportFrequency.DAILY, "Asia/Shanghai",
                params(List.of(k1, k2), List.of(pac)), start.minus(Duration.ofDays(1)), start, "d0");
        assertThat(none.get("state")).isEqualTo("READY");
        assertThat(none.get("row_count")).isEqualTo(0);
        assertThat(lines(content(jdbc, ((Number) none.get("id")).longValue())))
                .containsExactly(header(pacColumns()));
        assertThat((String) none.get("summary")).isEqualTo("2 台设备无权查看或已删除：" + k1 + "、" + k2);
    }

    /** 物模型中已删除（且从未上报）的测点：列头只写标识，整列为空。 */
    @Test
    void deletedPropertyEmptyColumn() throws Exception {
        String gone = unique("gone");
        insertProperty(productKey, gone, "已删测点", "DOUBLE", null, null, null, null, null);
        Instant start = yesterday();
        String k0 = keys.get(0);
        write(k0, pac + "=5.0", start.plusSeconds(60));
        awaitCount(client, k0, pac, 1);
        String params = params(List.of(k0), List.of(pac, gone));
        jdbc.update("delete from product_property where identifier = ?", gone);

        Map<String, Object> row = generate(ReportFrequency.DAILY, "Asia/Shanghai", params, start,
                start.plus(Duration.ofDays(1)), "d");

        assertThat(row.get("state")).isEqualTo("READY");
        List<String> lines = lines(content(jdbc, ((Number) row.get("id")).longValue()));
        assertThat(lines.get(0)).isEqualTo(header(pacColumns(), gone + " 平均," + gone + " 最小," + gone + " 最大"));
        assertThat(lines.get(1)).endsWith(",5,5,5,,,");
        assertThat(lines.subList(1, lines.size())).allSatisfy(l -> assertThat(l).endsWith(",,,"));
    }

    /** InfluxDB 400（如 HISTORY_SCAN_LIMIT）不重试：FAILED(QUERY_ERROR)。 */
    @Test
    void influx400IsQueryError() throws Exception {
        failHistory(ApiException.badRequest("HISTORY_SCAN_LIMIT"));
        Instant start = yesterday();
        write(keys.get(0), pac + "=1.0", start.plusSeconds(60));
        awaitCount(client, keys.get(0), pac, 1);

        Map<String, Object> row = generate(ReportFrequency.DAILY, "Asia/Shanghai",
                params(List.of(keys.get(0)), List.of(pac)), start, start.plus(Duration.ofDays(1)), "d");

        assertThat(row.get("state")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("QUERY_ERROR");
        assertThat(row.get("no_content")).isEqualTo(true);
    }

    /** InfluxDB 503：可重试，退回 PENDING、attempts = 1、退避 1 分钟。 */
    @Test
    void influx503Retries() throws Exception {
        failHistory(ApiException.unavailable("TIMESERIES_UNAVAILABLE"));
        Instant start = yesterday();
        write(keys.get(0), pac + "=1.0", start.plusSeconds(60));
        awaitCount(client, keys.get(0), pac, 1);

        Map<String, Object> row = generate(ReportFrequency.DAILY, "Asia/Shanghai",
                params(List.of(keys.get(0)), List.of(pac)), start, start.plus(Duration.ofDays(1)), "d");

        assertThat(row.get("state")).isEqualTo("PENDING");
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat((String) row.get("last_error")).contains("ApiException");
    }

    private void failHistory(ApiException e) {
        Answer<Object> fail = inv -> {
            if (Long.valueOf(tenant).equals(TenantContext.get())) {
                throw e;
            }
            return inv.callRealMethod();
        };
        // 周期起点为整点时走汇总，半小时时区走现查
        doAnswer(fail).when(history).aggregate(any(), any(), anyLong());
        doAnswer(fail).when(history).execute(any());
    }
}
