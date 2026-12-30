package dev.conduit.server.transfer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** 配置迁移（V0.7-C）：enforce 授权模式下，经接口搭好一个来源租户，导出后导入空租户。 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class ConfigTransferIT extends IntegrationTestBase {

    private static final String EMAIL = "duty@example.com";

    @Autowired
    ObjectMapper json;

    private long source;
    private String sourceAdmin;
    private long target;
    private String targetAdmin;
    private String productKey;

    @BeforeEach
    void setUp() throws Exception {
        source = createTenant("cfs-");
        sourceAdmin = admin(source);
        target = createTenant("cft-");
        targetAdmin = admin(target);
        ok(sourceAdmin, "POST", "/customers", "{\"code\":\"c-1\",\"name\":\"示例客户\",\"status\":\"ACTIVE\"}");
        ok(sourceAdmin, "POST", "/projects", "{\"code\":\"p-1\",\"name\":\"示例项目\",\"customerCode\":\"c-1\",\"status\":\"ACTIVE\"}");
        ok(sourceAdmin, "POST", "/sites", "{\"code\":\"s-1\",\"name\":\"示例站点\",\"projectCode\":\"p-1\",\"timezone\":\"Asia/Shanghai\",\"status\":\"ACTIVE\"}");
        // 下级的编码排在上级前面：导入时须自己排好先后
        ok(sourceAdmin, "POST", "/assets", "{\"code\":\"z-room\",\"name\":\"配电室\",\"siteCode\":\"s-1\",\"type\":\"房间\",\"status\":\"ACTIVE\"}");
        ok(sourceAdmin, "POST", "/assets", "{\"code\":\"a-cabinet\",\"name\":\"一号柜\",\"siteCode\":\"s-1\",\"parentCode\":\"z-room\",\"status\":\"ACTIVE\"}");
        ok(sourceAdmin, "POST", "/roles", "{\"roleKey\":\"CUSTOM_DUTY\",\"name\":\"值班员\",\"scopeMask\":\"PROJECT,SITE\",\"permissions\":[\"alarm.read\",\"alarm.ack\",\"device.read\"]}");
        productKey = ok(sourceAdmin, "POST", "/products", "{\"name\":\"温控器\",\"description\":\"演示\"}").path("productKey").asText();
        ok(sourceAdmin, "PUT", "/products/" + productKey + "/thing-model?mode=merge", """
                {"properties":[{"identifier":"temp","name":"温度","dataType":"DOUBLE","unit":"℃","minValue":-40,"maxValue":150.5,"decimals":1},
                {"identifier":"state","name":"状态","dataType":"ENUM","enumItems":[{"value":0,"label":"停"},{"value":1,"label":"开"}],"writable":true}]}""");
        ok(sourceAdmin, "POST", "/products/" + productKey + "/services", """
                {"identifier":"reset","name":"复位","inputParams":[{"identifier":"delay","name":"延时","dataType":"INT","min":0,"max":60,"required":false}],"timeoutSeconds":20}""");
        ok(sourceAdmin, "POST", "/alarm-rules", """
                {"name":"温度过高","type":"THRESHOLD","severity":"CRITICAL","productKey":"%s","siteCode":"s-1",
                "params":{"property":"temp","op":"GT","value":90.5,"durationMinutes":3,"recoverMinutes":1},"extraEmails":["%s"]}"""
                .formatted(productKey, EMAIL));
        ok(sourceAdmin, "POST", "/dashboards", """
                {"name":"运行总览","scope":{"projectCode":"p-1"},"layout":{"schema":1,"widgets":[
                {"id":"w1","type":"DEVICE_TABLE","title":"设备","x":0,"y":0,"w":12,"h":6,"config":{"scope":{"type":"SITE","code":"s-1"},"productKey":"%s","properties":["temp"],"limit":10}},
                {"id":"w2","type":"VALUE","title":"温度","x":12,"y":0,"w":6,"h":4,"config":{"deviceKey":"no-such-device","property":"temp"}}]}}"""
                .formatted(productKey));
        ok(sourceAdmin, "POST", "/report-schedules", """
                {"name":"每日告警","type":"ALARM_SUMMARY","params":{"severities":["CRITICAL"]},"scope":{"siteCode":"s-1"},
                "frequency":"DAILY","sendTime":"08:30","timezone":"Asia/Shanghai","extraEmails":["%s"]}""".formatted(EMAIL));
    }

    /** 导入空租户后再导出，除产品 Key 与规则启停外与原文件一致；再导一次全部不变。 */
    @Test
    void roundTrip() throws Exception {
        ObjectNode file = export(sourceAdmin, "");
        assertThat(file.toString()).doesNotContain(EMAIL, "\"id\":1", "secret");
        JsonNode preview = preview(targetAdmin, file, "KEEP");
        assertThat(preview.path("applied").asBoolean()).isFalse();
        assertThat(preview.path("counts").path("PROBLEM").asInt()).as(preview.toString()).isZero();
        assertThat(actions(preview)).containsEntry("PROJECT default", "UNCHANGED").containsEntry("PRODUCT 温控器", "CREATE");
        assertThat(item(preview, "PRODUCT", "温控器").path("notes").toString()).contains("已被占用");
        assertThat(item(preview, "DASHBOARD", "运行总览").path("notes").toString()).contains("1 个组件");
        assertThat(item(preview, "ALARM_RULE", "温度过高").path("notes").toString()).contains("停用");
        // 预览不留痕迹
        assertThat(count("product", target) + count("alarm_rule", target) + count("customer", target)).isZero();
        assertThat(count("project", target)).isEqualTo(1);

        JsonNode applied = apply(targetAdmin, file, "KEEP", preview);
        assertThat(applied.path("applied").asBoolean()).isTrue();
        assertThat(applied.path("items")).isEqualTo(preview.path("items"));
        ObjectNode copy = export(targetAdmin, "");
        String newKey = copy.path("products").path(0).path("productKey").asText();
        assertThat(newKey).isNotEqualTo(productKey);
        assertThat(copy.path("alarmRules").path(0).path("enabled").asBoolean()).isFalse();
        ((ObjectNode) copy.path("alarmRules").path(0)).put("enabled", true);
        assertThat(normalized(copy).toString().replace(newKey, productKey)).isEqualTo(normalized(file).toString());
        assertThat(jdbc.queryForObject("select enabled from report_schedule where tenant_id = ?", Boolean.class, target)).isFalse();

        // 同一文件再导：同一平台换了 Key，靠名称认出同一个产品
        JsonNode again = preview(targetAdmin, file, "OVERWRITE");
        assertThat(actions(again).values()).as(again.toString()).containsOnly("UNCHANGED");
    }

    /** 产品 Key 没人占用（另一套环境）时沿用；允许启用时规则按来源的状态启用。 */
    @Test
    void keepsFreeProductKeyAndEnablesRules() throws Exception {
        String free = unique("pk");
        ObjectNode file = (ObjectNode) json.readTree(export(sourceAdmin, "").toString().replace(productKey, free));
        ObjectNode body = body(file, "KEEP").put("enableRules", true);
        JsonNode preview = ok(targetAdmin, "POST", "/config-import/preview", body.toString());
        assertThat(item(preview, "PRODUCT", "温控器").path("notes")).isEmpty();
        ok(targetAdmin, "POST", "/config-import", body.put("digest", preview.path("digest").asText()).toString());
        JsonNode copy = export(targetAdmin, "sections=PRODUCTS,ALARM_RULES,DASHBOARDS");
        assertThat(copy.path("products").path(0).path("productKey").asText()).isEqualTo(free);
        assertThat(copy.path("alarmRules").path(0).path("enabled").asBoolean()).isTrue();
        assertThat(copy.path("dashboards").toString()).contains(free);
        assertThat(copy.has("sites")).isFalse();
        // 物模型缓存没有留下未提交时的内容
        assertThat(ok(targetAdmin, "GET", "/alarm-rules", null).path("items").path(0).path("propertyMissing").asBoolean()).isFalse();
    }

    /** 计算字段（V0.5-C）随产品迁移；没有公式的版本 1 文件仍能读，不会清掉目标里的公式。 */
    @Test
    void carriesComputedPropertiesAndReadsVersionOne() throws Exception {
        ok(sourceAdmin, "POST", "/products/" + productKey + "/properties",
                "{\"identifier\":\"tempF\",\"name\":\"华氏温度\",\"dataType\":\"DOUBLE\",\"decimals\":1,\"expression\":\"temp * 1.8 + 32\"}");
        ObjectNode file = export(sourceAdmin, "");
        assertThat(file.path("version").asInt()).isEqualTo(5);
        apply(targetAdmin, file, "KEEP", preview(targetAdmin, file, "KEEP"));
        assertThat(export(targetAdmin, "").toString()).contains("\"expression\":\"temp * 1.8 + 32\"");
        assertThat(actions(preview(targetAdmin, file, "OVERWRITE")).values()).containsOnly("UNCHANGED");

        ObjectNode old = (ObjectNode) json.readTree(file.toString().replace(",\"expression\":\"temp * 1.8 + 32\"", "").replace(",\"expression\":null", ""));
        old.put("version", 1);
        assertThat(old.toString()).doesNotContain("expression");
        apply(targetAdmin, old, "OVERWRITE", preview(targetAdmin, old, "OVERWRITE"));
        assertThat(export(targetAdmin, "").toString()).contains("\"expression\":\"temp * 1.8 + 32\"");
    }

    /** Modbus 点表（V1.1-B）随产品迁移，目标里多出来的测点保留。 */
    @Test
    void carriesModbusPoints() throws Exception {
        ok(sourceAdmin, "PUT", "/products/" + productKey + "/modbus-points",
                "{\"points\":[{\"property\":\"temp\",\"area\":\"HOLDING_REGISTER\",\"address\":7,\"dataType\":\"INT16\",\"scale\":0.10}]}");
        ObjectNode file = export(sourceAdmin, "");
        assertThat(file.toString()).contains("\"modbusPoints\":[{\"property\":\"temp\"");
        apply(targetAdmin, file, "KEEP", preview(targetAdmin, file, "KEEP"));
        assertThat(export(targetAdmin, "").toString()).contains("\"address\":7,\"dataType\":\"INT16\",\"scale\":0.1}");
        assertThat(actions(preview(targetAdmin, file, "OVERWRITE")).values()).containsOnly("UNCHANGED");
    }

    /** 有问题的项与依赖它的项不导入，其余照常。 */
    @Test
    void problemsDoNotBlockTheRest() throws Exception {
        ObjectNode file = export(sourceAdmin, "");
        ((ObjectNode) file.path("products").path(0).path("properties").path(0)).put("dataType", "NUMBER");
        ((ObjectNode) file.path("sites").path(0)).put("timezone", "中国/上海");
        ((ObjectNode) file.path("customers").path(0)).put("status", "UNKNOWN");
        JsonNode preview = preview(targetAdmin, file, "OVERWRITE");
        Map<String, String> actions = actions(preview);
        assertThat(actions).containsEntry("PRODUCT 温控器", "PROBLEM").containsEntry("ALARM_RULE 温度过高", "PROBLEM")
                .containsEntry("CUSTOMER 示例客户", "PROBLEM").containsEntry("PROJECT 示例项目", "PROBLEM")
                .containsEntry("ROLE 值班员", "CREATE");
        assertThat(item(preview, "PRODUCT", "温控器").path("problems").path(0).path("field").asText()).isEqualTo("temp");
        assertThat(item(preview, "ALARM_RULE", "温度过高").path("code").asText()).isEqualTo("CONFIG_DEPENDENCY_FAILED");
        assertThat(item(preview, "CUSTOMER", "示例客户").path("problems").path(0).path("message").asText()).isNotBlank()
                .doesNotContain("validation.");
        apply(targetAdmin, file, "OVERWRITE", preview);
        assertThat(count("product", target)).as("失败的产品整个退回").isZero();
        assertThat(jdbc.queryForObject("select count(*) from role_definition where tenant_id = ? and not built_in",
                Integer.class, target)).isEqualTo(1);
    }

    /** 保留现有的不动；覆盖时更新内容，但保留目标里的启停状态与邮箱，也不删多出来的属性。 */
    @Test
    void keepAndOverwrite() throws Exception {
        ObjectNode file = export(sourceAdmin, "");
        apply(targetAdmin, file, "KEEP", preview(targetAdmin, file, "KEEP"));
        String key = export(targetAdmin, "").path("products").path(0).path("productKey").asText();
        ok(targetAdmin, "POST", "/products/" + key + "/properties", "{\"identifier\":\"extra\",\"name\":\"多出来的\",\"dataType\":\"INT\"}");
        jdbc.update("update alarm_rule set enabled = true, extra_emails = '{keep@example.com}' where tenant_id = ?", target);
        ((ObjectNode) file.path("alarmRules").path(0)).put("severity", "MINOR");
        ((ObjectNode) file.path("dashboards").path(0)).put("description", "改过的说明");
        ((ObjectNode) file.path("reportSchedules").path(0)).put("sendTime", "09:15");
        ((ObjectNode) file.path("products").path(0).path("properties").path(0)).put("name", "绕组温度");
        ((ObjectNode) file.path("products").path(0).path("services").path(0)).put("name", "远程复位");

        assertThat(actions(preview(targetAdmin, file, "KEEP"))).containsEntry("ALARM_RULE 温度过高", "SKIP")
                .containsEntry("PRODUCT 温控器", "SKIP").containsEntry("SITE 示例站点", "UNCHANGED");
        JsonNode preview = preview(targetAdmin, file, "OVERWRITE");
        assertThat(preview.path("counts").path("UPDATE").asInt()).as(preview.toString()).isEqualTo(4);
        apply(targetAdmin, file, "OVERWRITE", preview);
        assertThat(jdbc.queryForMap("select severity, enabled, extra_emails::text emails from alarm_rule where tenant_id = ?", target))
                .containsEntry("severity", "MINOR").containsEntry("enabled", true).containsEntry("emails", "{keep@example.com}");
        JsonNode after = export(targetAdmin, "");
        assertThat(after.path("products").path(0).path("properties")).hasSize(3);
        assertThat(after.toString()).contains("绕组温度", "远程复位", "改过的说明", "09:15");

        // 数据类型不能改
        ((ObjectNode) file.path("products").path(0).path("properties").path(0)).put("dataType", "INT");
        ((ObjectNode) file.path("products").path(0).path("properties").path(0)).remove("decimals");
        assertThat(item(preview(targetAdmin, file, "OVERWRITE"), "PRODUCT", "温控器").path("action").asText()).isEqualTo("PROBLEM");
    }

    /** OPC UA 点表随产品迁移（V1.1-C）；目标的产品已有 Modbus 点表时这一项说明原因，不会两种都存。 */
    @Test
    void carriesOpcUaPoints() throws Exception {
        ok(sourceAdmin, "PUT", "/products/" + productKey + "/opcua-points",
                "{\"points\":[{\"property\":\"temp\",\"node\":\"ns=3;s={id}.T\",\"scale\":0.1}]}");
        ObjectNode file = export(sourceAdmin, "");
        assertThat(file.toString()).contains("\"opcuaPoints\":[{\"property\":\"temp\",\"node\":\"ns=3;s={id}.T\",\"scale\":0.1}]");
        apply(targetAdmin, file, "KEEP", preview(targetAdmin, file, "KEEP"));
        assertThat(export(targetAdmin, "").toString()).contains("\"opcuaPoints\":[{");
        assertThat(actions(preview(targetAdmin, file, "OVERWRITE")).values()).containsOnly("UNCHANGED");

        String key = export(targetAdmin, "").at("/products/0/productKey").asText();
        ok(targetAdmin, "PUT", "/products/" + key + "/opcua-points", "{\"points\":[]}");
        ok(targetAdmin, "PUT", "/products/" + key + "/modbus-points",
                "{\"points\":[{\"property\":\"temp\",\"area\":\"HOLDING_REGISTER\",\"address\":0,\"dataType\":\"INT16\"}]}");
        assertThat(item(preview(targetAdmin, file, "OVERWRITE"), "PRODUCT", "温控器").path("action").asText()).isEqualTo("PROBLEM");
    }

    /** 预览之后有变化、没带摘要、文件不对时都不做任何改动。 */
    @Test
    void rejectsStaleAndInvalidFiles() throws Exception {
        ObjectNode file = export(sourceAdmin, "");
        JsonNode preview = preview(targetAdmin, file, "KEEP");
        ok(targetAdmin, "POST", "/customers", "{\"code\":\"c-1\",\"name\":\"别人先建了\",\"status\":\"ACTIVE\"}");
        expect(call(targetAdmin, "POST", "/config-import", body(file, "KEEP").put("digest", preview.path("digest").asText()).toString()),
                409, "CONFIG_PREVIEW_STALE");
        assertThat(count("product", target)).isZero();
        expect(call(targetAdmin, "POST", "/config-import", body(file, "KEEP").toString()), 400, "INVALID_REQUEST");
        ObjectNode newer = file.deepCopy().put("version", 6).put("futureField", 1);
        expect(call(targetAdmin, "POST", "/config-import/preview", body(newer, "KEEP").toString()), 400, "CONFIG_VERSION_UNSUPPORTED");
        expect(call(targetAdmin, "POST", "/config-import/preview", body(file.deepCopy().put("prodcts", 1), "KEEP").toString()), 400, "UNKNOWN_FIELD");
        expect(call(targetAdmin, "POST", "/config-import/preview", "{\"file\":{\"a\":1}}"), 400, "CONFIG_FILE_INVALID");
        expect(call(targetAdmin, "POST", "/config-import/preview", "{\"file\":{\"format\":\"conduit-config\",\"version\":1}}"), 400, "CONFIG_FILE_INVALID");
        expect(call(targetAdmin, "POST", "/config-import/preview", "not json"), 400, "INVALID_REQUEST");
        expect(call(targetAdmin, "POST", "/config-import/preview", body(file, "DELETE").toString()), 400, "INVALID_REQUEST");
        ArrayNode twice = (ArrayNode) file.path("customers");
        twice.add(twice.get(0).deepCopy());
        assertThat(preview(targetAdmin, file, "KEEP").toString()).contains("CONFIG_DUPLICATE");
    }

    /** 只有租户级的管理员可用；自定义角色还要有所选内容的权限；API 密钥不能带角色，只读密钥不能导入。 */
    @Test
    void permissions() throws Exception {
        ObjectNode file = export(sourceAdmin, "");
        String projectAdmin = member(source, sourceAdmin, "[{\"roleKey\":\"PROJECT_ADMIN\",\"scopeType\":\"PROJECT\",\"projectCode\":\"p-1\"}]");
        String viewer = member(source, sourceAdmin, "[{\"roleKey\":\"VIEWER\",\"scopeType\":\"TENANT\"}]");
        for (String who : new String[] {projectAdmin, viewer}) {
            expect(call(who, "GET", "/config-export", null), 403, "FORBIDDEN");
            expect(call(who, "POST", "/config-import/preview", body(file, "KEEP").toString()), 403, "FORBIDDEN");
        }
        ok(sourceAdmin, "POST", "/roles", "{\"roleKey\":\"CUSTOM_MOVER\",\"name\":\"搬运\",\"scopeMask\":\"TENANT\",\"permissions\":[\"config.transfer\",\"product.read\"]}");
        String mover = member(source, sourceAdmin, "[{\"roleKey\":\"CUSTOM_MOVER\",\"scopeType\":\"TENANT\"}]");
        assertThat(export(mover, "sections=PRODUCTS").path("products")).hasSize(1);
        expect(call(mover, "GET", "/config-export", null), 403, "CONFIG_SECTION_FORBIDDEN");
        expect(call(mover, "POST", "/config-import/preview", body(export(mover, "sections=PRODUCTS"), "KEEP").toString()), 403, "CONFIG_SECTION_FORBIDDEN");

        String readOnly = apiKey(targetAdmin, "READ_ONLY");
        assertThat(export(readOnly, "").has("roles")).as("密钥缺省不带角色").isFalse();
        expect(call(readOnly, "GET", "/config-export?sections=ROLES", null), 403, "API_KEY_PATH_NOT_ALLOWED");
        String full = apiKey(targetAdmin, "FULL");
        expect(call(full, "POST", "/config-import/preview", body(file, "KEEP").toString()), 403, "API_KEY_PATH_NOT_ALLOWED");
        file.remove("roles");
        JsonNode preview = preview(readOnly, file, "KEEP");
        String apply = body(file, "KEEP").put("digest", preview.path("digest").asText()).toString();
        expect(call(readOnly, "POST", "/config-import", apply), 403, "API_KEY_READ_ONLY");
        assertThat(ok(full, "POST", "/config-import", apply).path("applied").asBoolean()).isTrue();
    }

    /** 浏览器会把 50.0 写成 50：按日累计规则与仪表盘里的数值经整数化后再导仍是「不变」（审查 3）。 */
    @Test
    void numbersSurviveTheBrowser() throws Exception {
        ok(sourceAdmin, "POST", "/alarm-rules", """
                {"name":"日发电量超限","type":"DAILY","severity":"MINOR","productKey":"%s",
                "params":{"property":"temp","method":"SUM","direction":"ABOVE","limit":50}}""".formatted(productKey));
        ObjectNode file = (ObjectNode) json.readTree(export(sourceAdmin, "").toString().replaceAll("(\\d)\\.0([,}\\]])", "$1$2"));
        assertThat(file.toString()).containsPattern("\"limit\":50[,}]");
        apply(targetAdmin, file, "KEEP", preview(targetAdmin, file, "KEEP"));
        assertThat(actions(preview(targetAdmin, file, "OVERWRITE")).values()).containsOnly("UNCHANGED");
    }

    /** 覆盖可以清空：项目去掉客户、资产去掉类型并对调上下级（审查 4）。 */
    @Test
    void overwriteClearsFields() throws Exception {
        ObjectNode file = export(sourceAdmin, "sections=ORGANIZATION");
        apply(targetAdmin, file, "KEEP", preview(targetAdmin, file, "KEEP"));
        file.path("projects").forEach(p -> ((ObjectNode) p).remove("customerCode"));
        file.path("assets").forEach(a -> {
            ObjectNode o = (ObjectNode) a;
            o.remove("type");
            if (o.path("code").asText().equals("z-room")) {
                o.put("parentCode", "a-cabinet");
            } else {
                o.remove("parentCode");
            }
        });
        JsonNode preview = preview(targetAdmin, file, "OVERWRITE");
        assertThat(preview.path("counts").path("PROBLEM").asInt()).as(preview.toString()).isZero();
        assertThat(preview.path("counts").path("UPDATE").asInt()).isEqualTo(3);
        apply(targetAdmin, file, "OVERWRITE", preview);
        assertThat(normalized(export(targetAdmin, "sections=ORGANIZATION"))).isEqualTo(normalized(file));
        assertThat(actions(preview(targetAdmin, file, "OVERWRITE")).values()).containsOnly("UNCHANGED");
    }

    /** 坏组件只影响它自己；没导入成功的产品连带仪表盘；目标里没有产品时有说明；产品重复不连累规则（审查 5、6、11、12）。 */
    @Test
    void referencesAndDuplicates() throws Exception {
        ObjectNode file = export(sourceAdmin, "");
        ObjectNode bad = file.path("dashboards").path(0).deepCopy();
        bad.put("name", "坏的");
        ((ObjectNode) bad.path("layout").path("widgets").path(1).path("config")).put("deviceKey", "a\u0000b");
        ((ArrayNode) file.path("dashboards")).add(bad);
        ((ArrayNode) file.path("products")).add(file.path("products").path(0).deepCopy());
        ((ObjectNode) file.path("alarmRules").path(0)).put("name", "  温度过高 ");
        JsonNode preview = preview(targetAdmin, file, "KEEP");
        assertThat(item(preview, "DASHBOARD", "坏的").path("action").asText()).isEqualTo("PROBLEM");
        assertThat(item(preview, "DASHBOARD", "运行总览").path("action").asText()).isEqualTo("CREATE");
        assertThat(item(preview, "ALARM_RULE", "温度过高").path("action").asText()).as(preview.toString()).isEqualTo("CREATE");
        assertThat(preview.toString()).contains("CONFIG_DUPLICATE");
        apply(targetAdmin, file, "KEEP", preview);
        assertThat(item(preview(targetAdmin, file, "KEEP"), "ALARM_RULE", "温度过高").path("action").asText()).isEqualTo("UNCHANGED");

        long empty = createTenant("cfe-");
        String emptyAdmin = admin(empty);
        ObjectNode only = export(sourceAdmin, "sections=DASHBOARDS");
        ((ObjectNode) only.path("dashboards").path(0)).remove("projectCode");
        assertThat(item(preview(emptyAdmin, only, "KEEP"), "DASHBOARD", "运行总览").path("notes").toString()).contains("引用的产品在这里不存在");
        ObjectNode broken = export(sourceAdmin, "");
        ((ObjectNode) broken.path("products").path(0).path("properties").path(0)).put("dataType", "NUMBER");
        assertThat(item(preview(emptyAdmin, broken, "KEEP"), "DASHBOARD", "运行总览").path("code").asText()).isEqualTo("CONFIG_DEPENDENCY_FAILED");
    }

    /** 目标报表里有已停用的收件人也能覆盖，并说明负责人会变（审查 8、9）。 */
    @Test
    void overwritesReportWithDisabledRecipient() throws Exception {
        ObjectNode file = export(sourceAdmin, "");
        apply(targetAdmin, file, "KEEP", preview(targetAdmin, file, "KEEP"));
        String gone = createUser(target, Roles.TENANT_VIEWER, false);
        String stays = createUser(target, Roles.TENANT_VIEWER, false);
        for (String u : new String[] {gone, stays}) {
            jdbc.update("insert into report_schedule_recipient (tenant_id, schedule_id, user_id) select ?, id, ? from report_schedule where tenant_id = ?",
                    target, userId(u), target);
        }
        jdbc.update("update app_user set status = 'DISABLED' where username = ?", gone);
        ((ObjectNode) file.path("reportSchedules").path(0)).put("sendTime", "10:00");
        JsonNode preview = preview(targetAdmin, file, "OVERWRITE");
        JsonNode item = item(preview, "REPORT_SCHEDULE", "每日告警");
        assertThat(item.path("action").asText()).as(item.toString()).isEqualTo("UPDATE");
        assertThat(item.path("notes").toString()).contains("负责人将改为", "去掉了 1 个已停用的收件人");
        apply(targetAdmin, file, "OVERWRITE", preview);
        assertThat(jdbc.queryForList("select user_id from report_schedule_recipient where tenant_id = ?", Long.class, target))
                .containsExactly(userId(stays));
    }

    /** 每一类的空对象、超长与怪异取值都成为「有问题」或 400，不会 500。 */
    @Test
    void malformedItemsNeverFailTheWholeRequest() throws Exception {
        String[] lists = {"customers", "projects", "sites", "assets", "roles", "products", "alarmRules", "dashboards", "reportSchedules"};
        ObjectNode file = json.createObjectNode().put("format", "conduit-config").put("version", 1);
        for (String l : lists) {
            ArrayNode a = file.putArray(l);
            a.addObject();
            ObjectNode o = a.addObject().put("name", "x\u0000".repeat(300));
            if (l.equals("alarmRules") || l.equals("reportSchedules")) {
                o.put("type", l.equals("alarmRules") ? "THRESHOLD" : "TELEMETRY").putObject("params").put("property", 5).put("limit", Double.MAX_VALUE).putArray("deviceKeys").addNull();
            }
            if (l.equals("dashboards")) {
                o.putObject("layout").putArray("widgets").addNull().add(1).addObject().put("config", "x");
            }
            if (l.equals("products")) {
                o.put("name", "怪产品").put("productKey", "中文 key").putArray("services").addObject();
                a.addObject().put("name", "怪产品二").putArray("properties").addObject().put("identifier", "a").putArray("enumItems").addObject();
            }
        }
        JsonNode preview = preview(targetAdmin, file, "OVERWRITE");
        assertThat(actions(preview).values()).as(preview.toString()).containsOnly("PROBLEM");
        for (String l : lists) {
            ObjectNode nulls = json.createObjectNode().put("format", "conduit-config").put("version", 1);
            nulls.putArray(l).addNull();
            assertThat(call(targetAdmin, "POST", "/config-import/preview", body(nulls, "KEEP").toString()).getStatus()).as(l).isEqualTo(400);
        }
        String many = "{\"file\":{\"format\":\"conduit-config\",\"version\":1,\"dashboards\":[{\"layout\":[" + "[],".repeat(300_000) + "[]]}]}}";
        expect(call(targetAdmin, "POST", "/config-import/preview", many), 400, "CONFIG_FILE_INVALID");
    }

    /** 预览进行中，同一租户带外键的写入（告警等）不能被挡住；同时处理的数量有上限（审查 1、2）。 */
    @Test
    void previewDoesNotBlockTheTenant() throws Exception {
        ObjectNode file = export(sourceAdmin, "sections=ORGANIZATION");
        ArrayNode assets = (ArrayNode) file.path("assets");
        for (int i = 0; i < 1500; i++) {
            assets.addObject().put("code", "blk-" + i).put("name", "资产" + i).put("siteCode", "s-1").put("status", "ACTIVE");
        }
        String request = body(file, "KEEP").toString();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Integer> first = pool.submit(() -> call(targetAdmin, "POST", "/config-import/preview", request).getStatus());
            Future<Integer> second = pool.submit(() -> call(sourceAdmin, "POST", "/config-import/preview", request).getStatus());
            Thread.sleep(1500);
            assertThat(first.isDone() || second.isDone()).as("两个预览应仍在进行，否则本用例没有意义").isFalse();
            long started = System.nanoTime();
            jdbc.update("insert into alarm_effect_key (tenant_id, effect_key) values (?, ?)", target, unique("k"));
            assertThat((System.nanoTime() - started) / 1_000_000).as("带租户外键的插入").isLessThan(500);
            expect(call(targetAdmin, "POST", "/config-import/preview", request), 429, "CONFIG_IMPORT_BUSY");
            assertThat(first.get()).isEqualTo(200);
            assertThat(second.get()).isEqualTo(200);
        }
    }

    /** 大文件：2,000 个资产在网关等待时间内完成。 */
    @Test
    void largeFile() throws Exception {
        ObjectNode file = export(sourceAdmin, "sections=ORGANIZATION");
        ArrayNode assets = (ArrayNode) file.path("assets");
        for (int i = 0; i < 2000; i++) {
            assets.addObject().put("code", "bulk-" + i).put("name", "资产" + i).put("siteCode", "s-1").put("status", "ACTIVE");
        }
        long started = System.nanoTime();
        JsonNode preview = preview(targetAdmin, file, "KEEP");
        long millis = (System.nanoTime() - started) / 1_000_000;
        System.out.println("config import preview of " + preview.path("items").size() + " items took " + millis + " ms");
        assertThat(preview.path("counts").path("PROBLEM").asInt()).isZero();
        assertThat(millis).isLessThan(60_000);
    }

    // ---------------------------------------------------------------- 辅助

    private String admin(long tenant) throws Exception {
        String token = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        ok(token, "GET", "/roles", null);
        return token;
    }

    private String member(long tenant, String admin, String bindings) throws Exception {
        String user = createUser(tenant, Roles.TENANT_VIEWER, false);
        ok(admin, "PUT", "/users/" + user + "/bindings", bindings);
        return bearer(login(user, TEST_PASSWORD));
    }

    private String apiKey(String token, String access) throws Exception {
        return "Bearer " + ok(token, "POST", "/me/api-keys", "{\"name\":\"%s\",\"access\":\"%s\"}".formatted(unique("k"), access))
                .path("token").asText();
    }

    private ObjectNode export(String token, String query) throws Exception {
        return (ObjectNode) ok(token, "GET", "/config-export" + (query.isEmpty() ? "" : "?" + query), null);
    }

    private ObjectNode body(JsonNode file, String mode) {
        ObjectNode b = json.createObjectNode().put("mode", mode);
        b.set("file", file);
        return b;
    }

    private JsonNode preview(String token, JsonNode file, String mode) throws Exception {
        return ok(token, "POST", "/config-import/preview", body(file, mode).toString());
    }

    private JsonNode apply(String token, JsonNode file, String mode, JsonNode preview) throws Exception {
        return ok(token, "POST", "/config-import", body(file, mode).put("digest", preview.path("digest").asText()).toString());
    }

    private static JsonNode item(JsonNode result, String type, String name) {
        for (JsonNode i : result.path("items")) {
            if (i.path("type").asText().equals(type) && i.path("name").asText().equals(name)) {
                return i;
            }
        }
        throw new AssertionError(type + " " + name + " not in " + result);
    }

    private static Map<String, String> actions(JsonNode result) {
        Map<String, String> out = new TreeMap<>();
        result.path("items").forEach(i -> {
            out.put(i.path("type").asText() + " " + i.path("name").asText(), i.path("action").asText());
            if (!i.path("key").isNull()) {
                out.put(i.path("type").asText() + " " + i.path("key").asText(), i.path("action").asText());
            }
        });
        return out;
    }

    private static ObjectNode normalized(ObjectNode file) {
        ObjectNode copy = file.deepCopy();
        copy.remove("exportedAt");
        copy.remove("source");
        return copy;
    }

    private int count(String table, long tenant) {
        return jdbc.queryForObject("select count(*) from " + table + " where tenant_id = ?", Integer.class, tenant);
    }

    private MockHttpServletResponse call(String token, String method, String path, String body) throws Exception {
        MockHttpServletRequestBuilder r = MockMvcRequestBuilders.request(HttpMethod.valueOf(method), java.net.URI.create("/api/v1" + path))
                .header(HttpHeaders.AUTHORIZATION, token);
        if (body != null) {
            r.contentType(MediaType.APPLICATION_JSON).content(body.getBytes(StandardCharsets.UTF_8));
        }
        return mvc.perform(r).andReturn().getResponse();
    }

    private JsonNode ok(String token, String method, String path, String body) throws Exception {
        MockHttpServletResponse r = call(token, method, path, body);
        String text = r.getContentAsString(StandardCharsets.UTF_8);
        assertThat(r.getStatus()).as(method + " " + path + " " + text).isBetween(200, 299);
        return text.isEmpty() ? json.nullNode() : json.readTree(text);
    }

    private void expect(MockHttpServletResponse r, int status, String code) throws Exception {
        String text = r.getContentAsString(StandardCharsets.UTF_8);
        assertThat(r.getStatus()).as(text).isEqualTo(status);
        assertThat(json.readTree(text).path("code").asText()).as(text).isEqualTo(code);
    }
}
