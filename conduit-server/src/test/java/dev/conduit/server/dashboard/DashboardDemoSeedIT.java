package dev.conduit.server.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V27 仪表盘演示数据（V0.6-A spec 6.1）：4 个演示租户各一个全租户范围的「运行总览」，西北新能源另有站点
 * {@code demo-site-1} 范围的「光伏电站大屏」；每个布局都能通过 {@link LayoutValidator} 且已是规范化形式；
 * 引用的设备属于该租户、属性在该设备产品的物模型中；重放种子不新增、不覆盖人工修改；产品或站点找不到时不写悬空的组件或范围；华南曲线含间歇在线水表以演示缺口断线。
 */
class DashboardDemoSeedIT extends IntegrationTestBase {

    private static final List<String> DEMO_TENANTS = List.of("default", "huadong-power", "huanan-water", "xibei-energy");
    private static final String OVERVIEW = "运行总览";
    private static final String SCREEN = "光伏电站大屏";

    @Autowired
    ObjectMapper json;

    private Map<String, Object> board(String tenantCode, String name) {
        return jdbc.queryForMap("""
                select d.*, d.layout::text as layout_text from dashboard d join tenant t on t.id = d.tenant_id
                where t.code = ? and d.name = ?
                """, tenantCode, name);
    }

    private JsonNode layout(Map<String, Object> board) throws IOException {
        return json.readTree((String) board.get("layout_text"));
    }

    private List<JsonNode> widgets(JsonNode layout, String type) {
        List<JsonNode> out = new ArrayList<>();
        layout.get("widgets").forEach(w -> {
            if (type.equals(w.get("type").asText())) {
                out.add(w);
            }
        });
        return out;
    }

    private static String seedSql() throws IOException {
        return StreamUtils.copyToString(new ClassPathResource("db/migration/V27__dashboard_demo.sql").getInputStream(),
                StandardCharsets.UTF_8);
    }

    /** 布局中按（设备 Key，属性标识）出现的全部引用；DEVICE_TABLE 记为（null，属性）并单独带 productKey 校验。 */
    private static List<String[]> deviceRefs(JsonNode layout) {
        List<String[]> refs = new ArrayList<>();
        for (JsonNode w : layout.get("widgets")) {
            JsonNode c = w.get("config");
            switch (w.get("type").asText()) {
                case "VALUE", "GAUGE" -> refs.add(new String[]{c.get("deviceKey").asText(), c.get("property").asText()});
                case "LINE" -> c.get("series").forEach(s ->
                        refs.add(new String[]{s.get("deviceKey").asText(), s.get("property").asText()}));
                case "BAR" -> c.get("deviceKeys").forEach(k ->
                        refs.add(new String[]{k.asText(), c.get("property").asText()}));
                default -> {
                }
            }
        }
        return refs;
    }

    @Test
    void overviewPerDemoTenant() throws IOException {
        for (String tenant : DEMO_TENANTS) {
            Map<String, Object> b = board(tenant, OVERVIEW);
            assertThat(b.get("scope_project_id")).as(tenant).isNull();
            assertThat(b.get("scope_site_id")).as(tenant).isNull();
            assertThat(b.get("created_by_name")).isEqualTo("演示数据");
            assertThat(b.get("updated_by_name")).isEqualTo("演示数据");
            assertThat(b.get("version")).isEqualTo(1);
            JsonNode layout = layout(b);
            Set<String> types = new LinkedHashSet<>();
            layout.get("widgets").forEach(w -> types.add(w.get("type").asText()));
            assertThat(types).as(tenant).containsExactlyInAnyOrder(
                    "DEVICE_STATUS", "ALARM_LIST", "VALUE", "GAUGE", "LINE", "BAR", "DEVICE_TABLE", "TEXT");
            assertThat(widgets(layout, "VALUE")).as(tenant).hasSize(2);
            assertThat(widgets(layout, "DEVICE_STATUS").get(0).at("/config/scope/type").asText()).isEqualTo("TENANT");
            assertThat(widgets(layout, "ALARM_LIST").get(0).at("/config/scope/type").asText()).isEqualTo("TENANT");
            assertThat(widgets(layout, "ALARM_LIST").get(0).at("/config/limit").asInt()).isEqualTo(10);
            JsonNode table = widgets(layout, "DEVICE_TABLE").get(0).get("config");
            assertThat(table.at("/scope/type").asText()).isEqualTo("SITE");
            assertThat(table.at("/scope/code").asText()).isEqualTo("demo-site-1");
            assertThat(table.get("properties")).hasSize(3);
        }
        // 抽查表格中的取值：华东 LINE 为 2 台电表 Ua + 1 台温控器 oilTemp，西北 BAR 为 10 台逆变器 eday
        JsonNode hd = layout(board("huadong-power", OVERVIEW));
        JsonNode series = widgets(hd, "LINE").get(0).at("/config/series");
        assertThat(series).hasSize(3);
        assertThat(series.get(0).get("property").asText()).isEqualTo("Ua");
        assertThat(series.get(1).get("property").asText()).isEqualTo("Ua");
        assertThat(series.get(2).get("deviceKey").asText()).isEqualTo("hd-transformer-01");
        assertThat(series.get(2).get("property").asText()).isEqualTo("oilTemp");
        JsonNode xbBar = widgets(layout(board("xibei-energy", OVERVIEW)), "BAR").get(0).get("config");
        assertThat(xbBar.get("property").asText()).isEqualTo("eday");
        assertThat(xbBar.get("deviceKeys")).hasSize(10);
        // 华南曲线另含按 Key 排序最后一台启用的智能水表（模拟器的间歇在线设备），用来演示缺口断线
        JsonNode hnSeries = widgets(layout(board("huanan-water", OVERVIEW)), "LINE").get(0).at("/config/series");
        String lastMeter = jdbc.queryForObject("""
                select d.device_key from device d join product p on p.id = d.product_id join tenant t on t.id = d.tenant_id
                where t.code = 'huanan-water' and p.product_key = 'qd68hs6nyyvjzdlp' and p.name = '智能水表'
                  and d.status = 'ENABLED'
                order by d.device_key desc limit 1
                """, String.class);
        assertThat(hnSeries).hasSize(4);
        assertThat(hnSeries.get(3).get("deviceKey").asText()).isEqualTo(lastMeter);
        assertThat(hnSeries.get(3).get("property").asText()).isEqualTo("flow");
        JsonNode hnValue = widgets(layout(board("huanan-water", OVERVIEW)), "VALUE").stream()
                .filter(w -> "ph".equals(w.at("/config/property").asText())).findFirst().orElseThrow();
        assertThat(hnValue.at("/config/thresholds/direction").asText()).isEqualTo("BELOW");
        assertThat(hnValue.at("/config/thresholds/warning").asDouble()).isEqualTo(6.5);

        // 只在演示租户
        assertThat(jdbc.queryForObject("select count(*) from dashboard where name = ? and created_by_name = '演示数据'",
                Integer.class, OVERVIEW)).isEqualTo(4);
    }

    @Test
    void bigScreenForXibei() throws IOException {
        Map<String, Object> b = board("xibei-energy", SCREEN);
        assertThat(b.get("scope_project_id")).isNull();
        assertThat(jdbc.queryForObject("select code from site where id = ?", String.class, b.get("scope_site_id")))
                .isEqualTo("demo-site-1");
        JsonNode layout = layout(b);
        assertThat(layout.at("/settings/timeRange/preset").asText()).isEqualTo("24h");
        assertThat(layout.at("/settings/refresh").asText()).isEqualTo("10s");
        assertThat(widgets(layout, "VALUE")).extracting(w -> w.at("/config/deviceKey").asText())
                .containsExactly("xb-pv-001", "xb-pv-005", "xb-pv-009", "xb-pv-013");
        assertThat(widgets(layout, "VALUE")).allMatch(w -> "pac".equals(w.at("/config/property").asText()));
        JsonNode gauge = widgets(layout, "GAUGE").get(0).get("config");
        assertThat(gauge.get("deviceKey").asText()).isEqualTo("xb-weather-east");
        assertThat(gauge.get("property").asText()).isEqualTo("irradiance");
        assertThat(gauge.get("max").asInt()).isEqualTo(1200);
        JsonNode series = widgets(layout, "LINE").get(0).at("/config/series");
        assertThat(series).hasSize(5);
        List<String> pairs = new ArrayList<>();
        series.forEach(s -> pairs.add(s.get("deviceKey").asText() + ":" + s.get("property").asText()));
        assertThat(pairs).containsExactly("xb-pv-001:pac", "xb-pv-005:pac", "xb-pv-009:pac", "xb-pv-013:pac",
                "xb-weather-east:irradiance");
        assertThat(widgets(layout, "BAR").get(0).at("/config/deviceKeys")).hasSize(4);
        for (String type : List.of("DEVICE_STATUS", "ALARM_LIST", "DEVICE_TABLE")) {
            JsonNode scope = widgets(layout, type).get(0).at("/config/scope");
            assertThat(scope.get("type").asText()).as(type).isEqualTo("SITE");
            assertThat(scope.get("code").asText()).as(type).isEqualTo("demo-site-1");
        }
        assertThat(jdbc.queryForObject("select count(*) from dashboard where name = ?", Integer.class, SCREEN))
                .isEqualTo(1);
    }

    @Test
    void allLayoutsPassValidator() throws IOException {
        List<Map<String, Object>> all = jdbc.queryForList(
                "select name, layout::text as layout_text from dashboard where created_by_name = '演示数据'");
        assertThat(all).hasSize(5);
        for (Map<String, Object> b : all) {
            JsonNode layout = json.readTree((String) b.get("layout_text"));
            // 种子已是规范化形式：校验通过，且补齐缺省值后与存储内容相同
            assertThat(LayoutValidator.validate(layout)).as((String) b.get("name")).isEqualTo(layout);
        }
    }

    @Test
    void referencesExistInTenantAndModel() throws IOException {
        List<Map<String, Object>> all = jdbc.queryForList("""
                select d.tenant_id, d.name, d.layout::text as layout_text from dashboard d
                where d.created_by_name = '演示数据'
                """);
        for (Map<String, Object> b : all) {
            long tenantId = ((Number) b.get("tenant_id")).longValue();
            JsonNode layout = json.readTree((String) b.get("layout_text"));
            for (String[] ref : deviceRefs(layout)) {
                // V17 的退役演示设备挂在演示产品下，按 Key 排序会排在前面；种子只取启用设备
                assertThat(ref[0]).as((String) b.get("name")).doesNotStartWith("demo-retired-");
                assertThat(jdbc.queryForObject("""
                        select count(*) from device d join product_property pp on pp.product_id = d.product_id
                        where d.tenant_id = ? and d.device_key = ? and pp.identifier = ?
                        """, Integer.class, tenantId, ref[0], ref[1]))
                        .as("%s %s.%s", b.get("name"), ref[0], ref[1]).isEqualTo(1);
            }
            for (JsonNode table : widgets(layout, "DEVICE_TABLE")) {
                JsonNode c = table.get("config");
                for (JsonNode prop : c.get("properties")) {
                    assertThat(jdbc.queryForObject("""
                            select count(*) from product p join product_property pp on pp.product_id = p.id
                            where p.tenant_id = ? and p.product_key = ? and pp.identifier = ?
                            """, Integer.class, tenantId, c.get("productKey").asText(), prop.asText()))
                            .as("%s %s", b.get("name"), prop.asText()).isEqualTo(1);
                }
                assertThat(jdbc.queryForObject("select count(*) from site where tenant_id = ? and code = ?",
                        Integer.class, tenantId, c.at("/scope/code").asText())).isEqualTo(1);
            }
        }
    }

    @Test
    void idempotentAndKeepsManualEdits() throws IOException {
        Map<String, Object> before = board("xibei-energy", OVERVIEW);
        long id = ((Number) before.get("id")).longValue();
        Integer count = jdbc.queryForObject("select count(*) from dashboard", Integer.class);
        String editedLayout = "{\"schema\": 1, \"settings\": {\"refresh\": \"1m\", \"timeRange\": {\"preset\": \"7d\"}}, \"widgets\": []}";
        try {
            jdbc.update("update dashboard set description = '人工修改', layout = ?::jsonb, version = version + 1, "
                    + "updated_by_name = 'someone' where id = ?", editedLayout, id);

            jdbc.execute(seedSql());

            assertThat(jdbc.queryForObject("select count(*) from dashboard", Integer.class)).isEqualTo(count);
            Map<String, Object> after = board("xibei-energy", OVERVIEW);
            assertThat(after.get("id")).isEqualTo(before.get("id"));
            assertThat(after.get("description")).isEqualTo("人工修改");
            assertThat(after.get("updated_by_name")).isEqualTo("someone");
            assertThat(json.readTree((String) after.get("layout_text"))).isEqualTo(json.readTree(editedLayout));
        } finally {
            jdbc.update("update dashboard set description = ?, layout = ?::jsonb, version = ?, updated_by_name = ? "
                            + "where id = ?", before.get("description"), before.get("layout_text"), before.get("version"),
                    before.get("updated_by_name"), id);
        }
    }

    @Test
    void noDanglingScopeWhenSiteMissing() throws IOException {
        long siteId = jdbc.queryForObject("""
                select s.id from site s join tenant t on t.id = s.tenant_id
                where t.code = 'default' and s.code = 'demo-site-1'
                """, Long.class);
        try {
            // 站点改编码后 demo-site-1 不存在，重建的看板不写引用它的 DEVICE_TABLE（不生成悬空范围）
            jdbc.update("update site set code = 'demo-site-1-renamed' where id = ?", siteId);
            jdbc.update("delete from dashboard d using tenant t where t.id = d.tenant_id and t.code = 'default' and d.name = ?",
                    OVERVIEW);

            jdbc.execute(seedSql());

            JsonNode layout = layout(board("default", OVERVIEW));
            assertThat(LayoutValidator.validate(layout)).isEqualTo(layout);
            assertThat(widgets(layout, "DEVICE_TABLE")).isEmpty();
            assertThat(widgets(layout, "DEVICE_STATUS")).hasSize(1);
        } finally {
            jdbc.update("update site set code = 'demo-site-1' where id = ?", siteId);
            jdbc.update("delete from dashboard d using tenant t where t.id = d.tenant_id and t.code = 'default' and d.name = ?",
                    OVERVIEW);
            jdbc.execute(seedSql());
        }
    }

    @Test
    void noDanglingWidgetWhenProductMissing() throws IOException {
        long productId = jdbc.queryForObject("""
                select p.id from product p join tenant t on t.id = p.tenant_id
                where t.code = 'default' and p.product_key = 'w2fd1snbpqtlbzhr'
                """, Long.class);
        try {
            // 环境传感器改名后不再被识别（产品按 Key + 名称识别），删掉默认租户的「运行总览」再重放种子
            jdbc.update("update product set name = '环境传感器（人工改名）' where id = ?", productId);
            jdbc.update("delete from dashboard d using tenant t where t.id = d.tenant_id and t.code = 'default' and d.name = ?",
                    OVERVIEW);

            jdbc.execute(seedSql());

            JsonNode layout = layout(board("default", OVERVIEW));
            assertThat(LayoutValidator.validate(layout)).isEqualTo(layout);
            // 引用环境传感器的 VALUE（temp）与 GAUGE（humidity）不写入，其余组件照常
            assertThat(widgets(layout, "GAUGE")).isEmpty();
            assertThat(widgets(layout, "VALUE")).hasSize(1);
            assertThat(widgets(layout, "VALUE").get(0).at("/config/property").asText()).isEqualTo("Ua");
            assertThat(deviceRefs(layout)).noneMatch(ref -> ref[0].startsWith("demo-env-"));
            assertThat(widgets(layout, "LINE")).hasSize(1);
            assertThat(widgets(layout, "BAR")).hasSize(1);
        } finally {
            jdbc.update("update product set name = '环境传感器' where id = ?", productId);
            jdbc.update("delete from dashboard d using tenant t where t.id = d.tenant_id and t.code = 'default' and d.name = ?",
                    OVERVIEW);
            jdbc.execute(seedSql());
        }
    }
}
