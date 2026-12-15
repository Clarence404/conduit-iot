package dev.conduit.server.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 仪表盘布局校验（V0.6-A spec 5.2、5.3）：八种组件、缺省值补齐、未知字段与类型、网格与重叠、各组件取值范围，错误带 JSON 路径。 */
class LayoutValidatorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode node(String json) {
        try {
            return JSON.readTree(json.replace('\'', '"'));
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** 期望抛 400 ApiException，code 与（非空时）path 相符。 */
    private static void assertRejected(JsonNode layout, String code, String path) {
        assertThatThrownBy(() -> LayoutValidator.validate(layout)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(e.code()).isEqualTo(code);
            if (path != null) {
                assertThat(e.properties()).containsEntry("path", path);
            }
        });
    }

    private static ObjectNode widget(String id, String type, int x, int y, String config) {
        ObjectNode w = JSON.createObjectNode();
        w.put("id", id).put("type", type).put("x", x).put("y", y).put("w", 6).put("h", 4);
        w.set("config", node(config));
        return w;
    }

    /** 只含给定组件的布局（不带 schema / settings，由校验器补齐）。 */
    private static ObjectNode layout(JsonNode... widgets) {
        ObjectNode root = JSON.createObjectNode();
        ArrayNode arr = root.putArray("widgets");
        for (JsonNode w : widgets) {
            arr.add(w);
        }
        return root;
    }

    private static ObjectNode valueWidget(String id, int x, int y) {
        return widget(id, "VALUE", x, y, "{'deviceKey':'inv-01','property':'pac'}");
    }

    /** 三个不重叠的 VALUE 后接一个配置可变的组件（下标 3）。 */
    private static ObjectNode withFourth(String type, String config) {
        return layout(valueWidget("a", 0, 0), valueWidget("b", 6, 0), valueWidget("c", 12, 0),
                widget("d", type, 18, 0, config));
    }

    @Test
    void acceptsAllEightTypes() {
        ObjectNode l = layout(
                widget("v", "VALUE", 0, 0, "{'deviceKey':'inv-01','property':'pac','unit':'kW','decimals':1,"
                        + "'thresholds':{'warning':80,'critical':95.5,'direction':'ABOVE'}}"),
                widget("g", "GAUGE", 6, 0, "{'deviceKey':'inv-01','property':'temp','min':0,'max':120.5,"
                        + "'thresholds':{'critical':10,'direction':'BELOW'}}"),
                widget("l", "LINE", 12, 0, "{'series':[{'deviceKey':'inv-01','property':'pac','label':'功率'},"
                        + "{'deviceKey':'inv-02','property':'pac'}]}"),
                widget("b", "BAR", 18, 0, "{'property':'pac','deviceKeys':['inv-01','inv-02'],'sort':'DESC'}"),
                widget("s", "DEVICE_STATUS", 0, 4, "{'scope':{'type':'TENANT'}}"),
                widget("t", "DEVICE_TABLE", 6, 4, "{'scope':{'type':'SITE','code':'demo-site'},'productKey':'pk01',"
                        + "'properties':['pac','temp'],'limit':10}"),
                widget("al", "ALARM_LIST", 12, 4, "{'scope':{'type':'ASSET','code':'demo-asset'},"
                        + "'severities':['CRITICAL','MAJOR'],'limit':5}"),
                widget("tx", "TEXT", 18, 4, "{'text':'<b>说明</b>\\n第二行'}"));
        l.put("schema", 1);
        JsonNode out = LayoutValidator.validate(l);
        assertThat(LayoutValidator.widgetCount(out)).isEqualTo(8);
        assertThat(out.get("widgets").get(7).get("config").get("text").asText()).isEqualTo("<b>说明</b>\n第二行");
    }

    @Test
    void fillsDefaults() {
        JsonNode out = LayoutValidator.validate(layout(
                widget("t", "DEVICE_TABLE", 0, 0, "{'scope':{'type':'TENANT'},'productKey':'pk01','properties':[]}"),
                widget("a", "ALARM_LIST", 6, 0, "{'scope':{'type':'PROJECT','code':'demo-pj'}}")));
        assertThat(out.get("schema").asInt()).isEqualTo(1);
        assertThat(out.get("settings").get("timeRange").get("preset").asText()).isEqualTo("24h");
        assertThat(out.get("settings").get("refresh").asText()).isEqualTo("30s");
        assertThat(out.get("widgets").get(0).get("config").get("limit").asInt()).isEqualTo(20);
        assertThat(out.get("widgets").get(1).get("config").get("limit").asInt()).isEqualTo(10);

        // 只给 refresh 时补 timeRange，给了的值保持不变
        JsonNode partial = node("{'settings':{'refresh':'off'},'widgets':[]}");
        JsonNode out2 = LayoutValidator.validate(partial);
        assertThat(out2.get("settings").get("refresh").asText()).isEqualTo("off");
        assertThat(out2.get("settings").get("timeRange").get("preset").asText()).isEqualTo("24h");
        // 输入不被修改
        assertThat(partial.has("schema")).isFalse();

        assertThat(LayoutValidator.validate(LayoutValidator.emptyLayout())).isEqualTo(LayoutValidator.emptyLayout());
        assertThat(LayoutValidator.widgetCount(LayoutValidator.emptyLayout())).isZero();
    }

    @Test
    void unknownTopLevelFieldHasPath() {
        assertRejected(node("{'widgets':[],'title':'x'}"), "INVALID_LAYOUT", "title");
        assertRejected(node("{'widgets':[],'settings':{'refreh':'30s'}}"), "INVALID_LAYOUT", "settings.refreh");
        assertRejected(node("{'widgets':[],'settings':{'timeRange':{'preset':'24h','from':1}}}"), "INVALID_LAYOUT",
                "settings.timeRange.from");
        assertRejected(node("{'widgets':[],'schema':2}"), "INVALID_LAYOUT", "schema");
        assertRejected(node("{'schema':1}"), "INVALID_LAYOUT", "widgets");
        assertRejected(node("[]"), "INVALID_LAYOUT", "$");
        ObjectNode extra = layout(valueWidget("a", 0, 0));
        ((ObjectNode) extra.get("widgets").get(0)).put("color", "red");
        assertRejected(extra, "INVALID_LAYOUT", "widgets[0].color");
    }

    @Test
    void unknownConfigFieldHasPath() {
        // DEVICE_TABLE 的属性字段名是 properties；VALUE 没有该字段
        assertRejected(withFourth("VALUE", "{'deviceKey':'inv-01','property':'pac','properties':['a']}"),
                "INVALID_LAYOUT", "widgets[3].config.properties");
        assertRejected(withFourth("VALUE", "{'deviceKey':'inv-01','property':'pac','thresholds':{'direction':'ABOVE','warn':1}}"),
                "INVALID_LAYOUT", "widgets[3].config.thresholds.warn");
        assertRejected(withFourth("LINE", "{'series':[{'deviceKey':'inv-01','property':'pac','color':'red'}]}"),
                "INVALID_LAYOUT", "widgets[3].config.series[0].color");
        assertRejected(withFourth("DEVICE_STATUS", "{'scope':{'type':'TENANT','name':'x'}}"),
                "INVALID_LAYOUT", "widgets[3].config.scope.name");
    }

    @Test
    void unknownWidgetType() {
        assertRejected(withFourth("PIE", "{}"), "INVALID_LAYOUT", "widgets[3].type");
        assertRejected(withFourth("value", "{'deviceKey':'inv-01','property':'pac'}"), "INVALID_LAYOUT", "widgets[3].type");
    }

    @Test
    void overlapRejected() {
        assertRejected(layout(valueWidget("a", 0, 0), valueWidget("b", 5, 3)), "LAYOUT_OVERLAP", "widgets[1]");
        // 边相接不算重叠
        LayoutValidator.validate(layout(valueWidget("a", 0, 0), valueWidget("b", 6, 0), valueWidget("c", 0, 4)));
    }

    @Test
    void outOfGridRejected() {
        ObjectNode w = valueWidget("a", 20, 0); // w 6 → 26 > 24
        assertRejected(layout(w), "LAYOUT_OVERLAP", "widgets[0]");
        ObjectNode exact = valueWidget("a", 18, 0); // 18 + 6 = 24 恰好
        LayoutValidator.validate(layout(exact));
        assertRejected(layout(valueWidget("a", 24, 0)), "INVALID_LAYOUT", "widgets[0].x");
        assertRejected(layout(valueWidget("a", -1, 0)), "INVALID_LAYOUT", "widgets[0].x");
        assertRejected(layout(valueWidget("a", 0, 200)), "INVALID_LAYOUT", "widgets[0].y");
        ObjectNode narrow = valueWidget("a", 0, 0);
        narrow.put("w", 1);
        assertRejected(layout(narrow), "INVALID_LAYOUT", "widgets[0].w");
        ObjectNode tall = valueWidget("a", 0, 0);
        tall.put("h", 25);
        assertRejected(layout(tall), "INVALID_LAYOUT", "widgets[0].h");
    }

    /** Review Focus 1：小数、字符串、null 一律 400 INVALID_LAYOUT 带路径，绝不 500。 */
    @Test
    void nonIntegerOrStringGridValuesRejectedWithPath() {
        ObjectNode decimal = valueWidget("a", 0, 0);
        decimal.put("x", 1.5);
        assertRejected(layout(decimal), "INVALID_LAYOUT", "widgets[0].x");

        ObjectNode wholeDecimal = valueWidget("a", 0, 0);
        wholeDecimal.put("y", 1.0);
        assertRejected(layout(wholeDecimal), "INVALID_LAYOUT", "widgets[0].y");

        ObjectNode string = valueWidget("a", 0, 0);
        string.put("w", "6");
        assertRejected(layout(string), "INVALID_LAYOUT", "widgets[0].w");

        ObjectNode nullH = valueWidget("a", 0, 0);
        nullH.putNull("h");
        assertRejected(layout(nullH), "INVALID_LAYOUT", "widgets[0].h");

        ObjectNode huge = valueWidget("a", 0, 0);
        huge.put("x", new java.math.BigInteger("99999999999999999999999"));
        assertRejected(layout(huge), "INVALID_LAYOUT", "widgets[0].x");

        ObjectNode nullConfig = valueWidget("a", 0, 0);
        nullConfig.putNull("config");
        assertRejected(layout(nullConfig), "INVALID_LAYOUT", "widgets[0].config");

        ObjectNode missing = valueWidget("a", 0, 0);
        missing.remove("h");
        assertRejected(layout(missing), "INVALID_LAYOUT", "widgets[0].h");

        assertRejected(withFourth("DEVICE_TABLE", "{'scope':{'type':'TENANT'},'productKey':'pk','properties':[],'limit':'5'}"),
                "INVALID_LAYOUT", "widgets[3].config.limit");
        assertRejected(withFourth("VALUE", "{'deviceKey':'inv-01','property':'pac','decimals':1.5}"),
                "INVALID_LAYOUT", "widgets[3].config.decimals");
        assertRejected(node("{'widgets':[],'schema':'1'}"), "INVALID_LAYOUT", "schema");
        assertRejected(node("{'widgets':[],'settings':{'timeRange':{'from':1.5,'to':100000}}}"), "INVALID_LAYOUT",
                "settings.timeRange.from");
        assertRejected(node("{'widgets':[null]}"), "INVALID_LAYOUT", "widgets[0]");
        assertRejected(node("{'widgets':[],'settings':null}"), "INVALID_LAYOUT", "settings");
    }

    @Test
    void thirtyOneWidgetsRejected() {
        ObjectNode ok = layout();
        ArrayNode arr = (ArrayNode) ok.get("widgets");
        for (int i = 0; i < LayoutValidator.MAX_WIDGETS; i++) {
            arr.add(valueWidget("w" + i, (i % 4) * 6, (i / 4) * 4));
        }
        assertThat(LayoutValidator.widgetCount(LayoutValidator.validate(ok))).isEqualTo(30);
        arr.add(valueWidget("w30", 0, 40));
        assertRejected(ok, "TOO_MANY_WIDGETS", "widgets");
    }

    @Test
    void overMaxBytesRejected() {
        // 超长未知字段使总量超过 256 KiB：先判大小，报 LAYOUT_TOO_LARGE 而不是字段错误
        ObjectNode big = layout();
        big.put("padding", "x".repeat(LayoutValidator.MAX_BYTES));
        assertRejected(big, "LAYOUT_TOO_LARGE", null);

        // 30 个 TEXT 各 2000 个三字节汉字（约 180 KB）的合法布局通过；按 PostgreSQL jsonb 文本形式计字节，不会撞上数据库 check
        ObjectNode near = layout();
        ArrayNode arr = (ArrayNode) near.get("widgets");
        for (int i = 0; i < LayoutValidator.MAX_WIDGETS; i++) {
            ObjectNode w = widget("w" + i, "TEXT", (i % 4) * 6, (i / 4) * 4, "{}");
            ((ObjectNode) w.get("config")).put("text", "汉".repeat(2000));
            arr.add(w);
        }
        JsonNode out = LayoutValidator.validate(near);
        assertThat(LayoutValidator.jsonbTextBytes(out)).isLessThanOrEqualTo(LayoutValidator.MAX_BYTES);
        // jsonb 文本在冒号与逗号后各多一个空格
        assertThat(LayoutValidator.jsonbTextBytes(node("{'a':[1,2],'b':{}}"))).isEqualTo("{\"a\": [1, 2], \"b\": {}}".length());
    }

    @Test
    void duplicateWidgetIdRejected() {
        assertRejected(layout(valueWidget("a", 0, 0), valueWidget("a", 6, 0)), "INVALID_LAYOUT", "widgets[1].id");
        assertRejected(layout(valueWidget("bad id", 0, 0)), "INVALID_LAYOUT", "widgets[0].id");
        assertRejected(layout(valueWidget("x".repeat(33), 0, 0)), "INVALID_LAYOUT", "widgets[0].id");
        ObjectNode longTitle = valueWidget("a", 0, 0);
        longTitle.put("title", "标".repeat(65));
        assertRejected(layout(longTitle), "INVALID_LAYOUT", "widgets[0].title");
        ObjectNode nullTitle = valueWidget("a", 0, 0);
        nullTitle.putNull("title");
        LayoutValidator.validate(layout(nullTitle));
    }

    @Test
    void textOver2000Rejected() {
        ObjectNode ok = widget("t", "TEXT", 0, 0, "{}");
        ((ObjectNode) ok.get("config")).put("text", "字".repeat(2000));
        LayoutValidator.validate(layout(ok));
        ObjectNode over = widget("t", "TEXT", 0, 0, "{}");
        ((ObjectNode) over.get("config")).put("text", "字".repeat(2001));
        assertRejected(layout(over), "INVALID_LAYOUT", "widgets[0].config.text");
        assertRejected(layout(widget("t", "TEXT", 0, 0, "{}")), "INVALID_LAYOUT", "widgets[0].config.text");
    }

    @Test
    void thresholdsNeedDirection() {
        assertRejected(withFourth("VALUE", "{'deviceKey':'inv-01','property':'pac','thresholds':{'warning':1}}"),
                "INVALID_LAYOUT", "widgets[3].config.thresholds.direction");
        assertRejected(withFourth("VALUE", "{'deviceKey':'inv-01','property':'pac','thresholds':{'warning':1,'direction':'UP'}}"),
                "INVALID_LAYOUT", "widgets[3].config.thresholds.direction");
        assertRejected(withFourth("VALUE", "{'deviceKey':'inv-01','property':'pac','thresholds':{'warning':'1','direction':'ABOVE'}}"),
                "INVALID_LAYOUT", "widgets[3].config.thresholds.warning");
    }

    @Test
    void gaugeMinMustBeBelowMax() {
        assertRejected(withFourth("GAUGE", "{'deviceKey':'inv-01','property':'t','min':10,'max':10}"),
                "INVALID_LAYOUT", "widgets[3].config.max");
        assertRejected(withFourth("GAUGE", "{'deviceKey':'inv-01','property':'t','min':0}"),
                "INVALID_LAYOUT", "widgets[3].config.max");
        LayoutValidator.validate(withFourth("GAUGE", "{'deviceKey':'inv-01','property':'t','min':-0.5,'max':0}"));
    }

    @Test
    void timeRangeSpanBounds() {
        long from = 1_700_000_000_000L;
        String tpl = "{'widgets':[],'settings':{'timeRange':{'from':%d,'to':%d}}}";
        assertRejected(node(String.format(tpl, from, from + 59_000)), "INVALID_LAYOUT", "settings.timeRange");
        assertRejected(node(String.format(tpl, from, from + 30L * 86_400_000 + 1)), "INVALID_LAYOUT", "settings.timeRange");
        LayoutValidator.validate(node(String.format(tpl, from, from + 60_000)));
        LayoutValidator.validate(node(String.format(tpl, from, from + 30L * 86_400_000)));
        assertRejected(node("{'widgets':[],'settings':{'timeRange':{'preset':'2h'}}}"), "INVALID_LAYOUT",
                "settings.timeRange.preset");
        assertRejected(node("{'widgets':[],'settings':{'timeRange':{'from':1}}}"), "INVALID_LAYOUT", "settings.timeRange.to");
        assertRejected(node("{'widgets':[],'settings':{'refresh':'15s'}}"), "INVALID_LAYOUT", "settings.refresh");
        for (String p : new String[]{"1h", "6h", "24h", "7d", "30d"}) {
            LayoutValidator.validate(node("{'widgets':[],'settings':{'timeRange':{'preset':'" + p + "'}}}"));
        }
    }

    @Test
    void scopeShape() {
        assertRejected(withFourth("DEVICE_STATUS", "{'scope':{'type':'TENANT','code':'x1'}}"),
                "INVALID_LAYOUT", "widgets[3].config.scope.code");
        assertRejected(withFourth("DEVICE_STATUS", "{'scope':{'type':'ASSET'}}"),
                "INVALID_LAYOUT", "widgets[3].config.scope.code");
        assertRejected(withFourth("DEVICE_STATUS", "{'scope':{'type':'REGION','code':'x1'}}"),
                "INVALID_LAYOUT", "widgets[3].config.scope.type");
        assertRejected(withFourth("DEVICE_STATUS", "{'scope':{'type':'SITE','code':'Bad Code'}}"),
                "INVALID_LAYOUT", "widgets[3].config.scope.code");
        assertRejected(withFourth("DEVICE_STATUS", "{}"), "INVALID_LAYOUT", "widgets[3].config.scope");
    }

    @Test
    void identifierAndKeyFormats() {
        assertRejected(withFourth("VALUE", "{'deviceKey':'inv-01','property':'1pac'}"),
                "INVALID_LAYOUT", "widgets[3].config.property");
        assertRejected(withFourth("VALUE", "{'deviceKey':'','property':'pac'}"),
                "INVALID_LAYOUT", "widgets[3].config.deviceKey");
        assertRejected(withFourth("VALUE", "{'deviceKey':'" + "k".repeat(33) + "','property':'pac'}"),
                "INVALID_LAYOUT", "widgets[3].config.deviceKey");
        assertRejected(withFourth("VALUE", "{'deviceKey':'inv 01','property':'pac'}"),
                "INVALID_LAYOUT", "widgets[3].config.deviceKey");
        assertRejected(withFourth("VALUE", "{'property':'pac'}"), "INVALID_LAYOUT", "widgets[3].config.deviceKey");
        assertRejected(withFourth("VALUE", "{'deviceKey':'inv-01','property':'pac','unit':'" + "u".repeat(17) + "'}"),
                "INVALID_LAYOUT", "widgets[3].config.unit");
        assertRejected(withFourth("VALUE", "{'deviceKey':'inv-01','property':'pac','decimals':7}"),
                "INVALID_LAYOUT", "widgets[3].config.decimals");
        assertRejected(withFourth("DEVICE_TABLE", "{'scope':{'type':'TENANT'},'productKey':'','properties':[]}"),
                "INVALID_LAYOUT", "widgets[3].config.productKey");
        assertRejected(withFourth("DEVICE_TABLE", "{'scope':{'type':'TENANT'},'productKey':'pk','properties':['ok','bad-id']}"),
                "INVALID_LAYOUT", "widgets[3].config.properties[1]");
        assertRejected(withFourth("BAR", "{'property':'pac','deviceKeys':['a1',3],'sort':'NONE'}"),
                "INVALID_LAYOUT", "widgets[3].config.deviceKeys[1]");
        assertRejected(withFourth("LINE", "{'series':[{'deviceKey':'inv-01','property':'pac','label':'" + "标".repeat(65) + "'}]}"),
                "INVALID_LAYOUT", "widgets[3].config.series[0].label");
    }

    @Test
    void listBounds() {
        StringBuilder series = new StringBuilder();
        for (int i = 0; i < 9; i++) {
            series.append(i == 0 ? "" : ",").append("{'deviceKey':'d").append(i).append("x','property':'pac'}");
        }
        assertRejected(withFourth("LINE", "{'series':[" + series + "]}"), "INVALID_LAYOUT", "widgets[3].config.series");
        assertRejected(withFourth("LINE", "{'series':[]}"), "INVALID_LAYOUT", "widgets[3].config.series");

        StringBuilder keys = new StringBuilder();
        for (int i = 0; i < 21; i++) {
            keys.append(i == 0 ? "" : ",").append("'dev").append(i).append("'");
        }
        assertRejected(withFourth("BAR", "{'property':'pac','deviceKeys':[" + keys + "],'sort':'NONE'}"),
                "INVALID_LAYOUT", "widgets[3].config.deviceKeys");
        assertRejected(withFourth("BAR", "{'property':'pac','deviceKeys':[],'sort':'NONE'}"),
                "INVALID_LAYOUT", "widgets[3].config.deviceKeys");
        assertRejected(withFourth("BAR", "{'property':'pac','deviceKeys':['dev1','dev1'],'sort':'NONE'}"),
                "INVALID_LAYOUT", "widgets[3].config.deviceKeys[1]");
        assertRejected(withFourth("BAR", "{'property':'pac','deviceKeys':['dev1'],'sort':'UP'}"),
                "INVALID_LAYOUT", "widgets[3].config.sort");

        assertRejected(withFourth("DEVICE_TABLE",
                        "{'scope':{'type':'TENANT'},'productKey':'pk','properties':['a','b','c','d','e','f','g']}"),
                "INVALID_LAYOUT", "widgets[3].config.properties");
        assertRejected(withFourth("DEVICE_TABLE", "{'scope':{'type':'TENANT'},'productKey':'pk','properties':[],'limit':51}"),
                "INVALID_LAYOUT", "widgets[3].config.limit");
        assertRejected(withFourth("DEVICE_TABLE", "{'scope':{'type':'TENANT'},'productKey':'pk','properties':[],'limit':0}"),
                "INVALID_LAYOUT", "widgets[3].config.limit");
        LayoutValidator.validate(withFourth("DEVICE_TABLE",
                "{'scope':{'type':'TENANT'},'productKey':'pk','properties':['a','b','c','d','e','f'],'limit':50}"));

        assertRejected(withFourth("ALARM_LIST", "{'scope':{'type':'TENANT'},'limit':21}"),
                "INVALID_LAYOUT", "widgets[3].config.limit");
        assertRejected(withFourth("ALARM_LIST", "{'scope':{'type':'TENANT'},'severities':['CRITICAL','WARNING']}"),
                "INVALID_LAYOUT", "widgets[3].config.severities[1]");
        LayoutValidator.validate(withFourth("ALARM_LIST", "{'scope':{'type':'TENANT'},'severities':['MINOR'],'limit':20}"));
    }
}
