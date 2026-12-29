package dev.conduit.server.thingmodel;

import com.jayway.jsonpath.JsonPath;
import org.springframework.beans.factory.annotation.Autowired;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItems;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ThingModelApiIT extends IntegrationTestBase {

    static final String UA = """
            {"identifier":"Ua","name":"A 相电压","dataType":"DOUBLE","unit":"V","minValue":0,"maxValue":500,"decimals":1}""";
    static final String ST = """
            {"identifier":"st","name":"状态","dataType":"ENUM","enumItems":[{"value":0,"label":"停止"},{"value":1,"label":"运行"}]}""";
    static final String MODE = """
            {"identifier":"mode","name":"模式","dataType":"TEXT","description":"运行模式"}""";

    String auth;

    @Autowired
    LatestValueStore latest;

    @BeforeEach
    void login() throws Exception {
        auth = bearer(loginAsAdmin());
    }

    private String createProduct() throws Exception {
        String body = mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"tm\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.productKey");
    }

    private ResultActions postProperty(String pk, String json) throws Exception {
        return mvc.perform(post("/api/v1/products/{pk}/properties", pk).header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions putProperty(String pk, String identifier, String json) throws Exception {
        return mvc.perform(put("/api/v1/products/{pk}/properties/{id}", pk, identifier)
                .header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions listProperties(String pk) throws Exception {
        return mvc.perform(get("/api/v1/products/{pk}/properties", pk).header(HttpHeaders.AUTHORIZATION, auth));
    }

    private ResultActions importModel(String pk, String mode, String json) throws Exception {
        return mvc.perform(put("/api/v1/products/{pk}/thing-model", pk).param("mode", mode)
                .header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private String export(String pk) throws Exception {
        return mvc.perform(get("/api/v1/products/{pk}/thing-model", pk).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    @Test
    void createListUpdateDelete() throws Exception {
        String pk = createProduct();

        postProperty(pk, UA).andExpect(status().isCreated())
                .andExpect(jsonPath("$.identifier").value("Ua"))
                .andExpect(jsonPath("$.dataType").value("DOUBLE"))
                .andExpect(jsonPath("$.maxValue").value(500.0))
                .andExpect(jsonPath("$.decimals").value(1));
        postProperty(pk, ST).andExpect(status().isCreated())
                .andExpect(jsonPath("$.enumItems[1].label").value("运行"));

        listProperties(pk).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].identifier").value("Ua"))
                .andExpect(jsonPath("$[1].identifier").value("st"));

        putProperty(pk, "Ua", """
                {"name":"A 相电压（新）","dataType":"DOUBLE","unit":"kV","decimals":3}""")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("A 相电压（新）"))
                .andExpect(jsonPath("$.unit").value("kV"))
                .andExpect(jsonPath("$.maxValue").doesNotExist());

        mvc.perform(delete("/api/v1/products/{pk}/properties/Ua", pk).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());
        listProperties(pk).andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void duplicateIdentifierIsConflict() throws Exception {
        String pk = createProduct();
        postProperty(pk, UA).andExpect(status().isCreated());

        postProperty(pk, UA).andExpect(status().isConflict());
    }

    @Test
    void changingDataTypeIsConflict() throws Exception {
        String pk = createProduct();
        postProperty(pk, UA).andExpect(status().isCreated());

        putProperty(pk, "Ua", "{\"name\":\"x\",\"dataType\":\"INT\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("数据类型不可修改"));
    }

    @Test
    void invalidPropertiesAreBadRequest() throws Exception {
        String pk = createProduct();
        for (String json : new String[]{
                "{\"identifier\":\"1a\",\"name\":\"x\",\"dataType\":\"DOUBLE\"}",
                "{\"identifier\":\"time\",\"name\":\"x\",\"dataType\":\"DOUBLE\"}",
                "{\"identifier\":\"a\",\"name\":\"x\",\"dataType\":\"FLOAT\"}",
                "{\"identifier\":\"a\",\"name\":\"x\",\"dataType\":\"DOUBLE\",\"minValue\":5,\"maxValue\":1}",
                "{\"identifier\":\"a\",\"name\":\"x\",\"dataType\":\"BOOL\",\"minValue\":0}",
                "{\"identifier\":\"a\",\"name\":\"x\",\"dataType\":\"ENUM\"}",
                "{\"identifier\":\"a\",\"name\":\"x\",\"dataType\":\"ENUM\",\"enumItems\":[{\"value\":1.5,\"label\":\"x\"}]}",
                "{\"identifier\":\"a\",\"name\":\"x\",\"dataType\":\"DOUBLE\",\"decimals\":7}"}) {
            postProperty(pk, json).andExpect(status().isBadRequest());
        }
        listProperties(pk).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void moreThan200PropertiesIsConflict() throws Exception {
        String pk = createProduct();
        jdbc.update("insert into product_property (tenant_id, product_id, identifier, name, data_type) "
                + "select p.tenant_id, p.id, 'p' || g, 'p' || g, 'DOUBLE' from product p, generate_series(1, 200) g "
                + "where p.product_key = ?", pk);

        postProperty(pk, UA).andExpect(status().isConflict());
    }

    @Test
    void unknownPropertyIsNotFound() throws Exception {
        String pk = createProduct();

        putProperty(pk, "nope", "{\"name\":\"x\",\"dataType\":\"DOUBLE\"}").andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/products/{pk}/properties/nope", pk).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound());
    }

    @Test
    void otherTenantsProductIsNotFound() throws Exception {
        TestDevice foreign = createDevice(createTenant("tm-"), "ENABLED");

        listProperties(foreign.productKey()).andExpect(status().isNotFound());
        postProperty(foreign.productKey(), UA).andExpect(status().isNotFound());
        importModel(foreign.productKey(), "merge", "{\"properties\":[]}").andExpect(status().isNotFound());
    }

    @Test
    void writableFlagRoundTripsThroughApiAndImport() throws Exception {
        String a = createProduct();
        postProperty(a, UA).andExpect(status().isCreated()).andExpect(jsonPath("$.writable").value(false));
        postProperty(a, ST.replace("\"name\"", "\"writable\":true,\"name\""))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.writable").value(true));

        // 修改时不带 writable 保持原值；显式给出才改
        putProperty(a, "st", ST).andExpect(status().isOk()).andExpect(jsonPath("$.writable").value(true));
        putProperty(a, "Ua", UA.replace("\"name\"", "\"writable\":true,\"name\""))
                .andExpect(status().isOk()).andExpect(jsonPath("$.writable").value(true));
        putProperty(a, "Ua", UA.replace("\"name\"", "\"writable\":false,\"name\""))
                .andExpect(status().isOk()).andExpect(jsonPath("$.writable").value(false));

        String exported = export(a);
        assertThat(JsonPath.<java.util.List<Boolean>>read(exported, "$.properties[?(@.identifier=='st')].writable").get(0)).isTrue();
        assertThat(JsonPath.<java.util.List<Boolean>>read(exported, "$.properties[?(@.identifier=='Ua')].writable").get(0)).isFalse();

        String b = createProduct();
        importModel(b, "replace", exported).andExpect(status().isOk());
        assertThat(export(b)).isEqualTo(exported);
        // 合并导入不带 writable 时保持原值
        importModel(b, "merge", "{\"properties\":[" + ST + "]}").andExpect(status().isOk());
        assertThat(JsonPath.<java.util.List<Boolean>>read(export(b), "$.properties[?(@.identifier=='st')].writable").get(0)).isTrue();
    }

    @Test
    void exportThenImportRoundTrips() throws Exception {
        String a = createProduct();
        postProperty(a, UA).andExpect(status().isCreated());
        postProperty(a, ST).andExpect(status().isCreated());
        postProperty(a, MODE).andExpect(status().isCreated());
        String exported = export(a);
        assertThat(JsonPath.<Integer>read(exported, "$.properties.length()")).isEqualTo(3);
        assertThat(JsonPath.<java.util.Map<String, Object>>read(exported, "$.properties[0]"))
                .containsOnlyKeys("identifier", "name", "dataType", "unit", "minValue", "maxValue", "decimals",
                        "enumItems", "description", "writable", "expression");

        String b = createProduct();
        importModel(b, "replace", exported).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3));

        assertThat(export(b)).isEqualTo(exported);
    }

    @Test
    void failedImportChangesNothingAndListsAllErrors() throws Exception {
        String pk = createProduct();
        postProperty(pk, UA).andExpect(status().isCreated());

        importModel(pk, "merge", """
                {"properties":[
                  {"identifier":"Ib","name":"B 相电流","dataType":"DOUBLE"},
                  {"identifier":"Ua","name":"A 相电压","dataType":"INT"},
                  {"identifier":"1bad","name":"x","dataType":"DOUBLE"}]}""")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[*].identifier", hasItems("Ua", "1bad")));

        listProperties(pk).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].identifier").value("Ua"));
    }

    @Test
    void mergeKeepsOthersAndReplaceDeletesThem() throws Exception {
        String pk = createProduct();
        postProperty(pk, UA).andExpect(status().isCreated());
        postProperty(pk, MODE).andExpect(status().isCreated());

        importModel(pk, "merge", "{\"properties\":[" + ST + "]}").andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3));
        importModel(pk, "replace", "{\"properties\":[" + ST + "]}").andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].identifier").value("st"));
    }

    @Test
    void importOver200IsRejectedAndBadModeIsBadRequest() throws Exception {
        String pk = createProduct();
        StringBuilder json = new StringBuilder("{\"properties\":[");
        for (int i = 0; i < 201; i++) {
            json.append(i == 0 ? "" : ",").append("{\"identifier\":\"p").append(i)
                    .append("\",\"name\":\"p\",\"dataType\":\"DOUBLE\"}");
        }
        json.append("]}");

        importModel(pk, "replace", json.toString()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.length()").value(1));
        importModel(pk, "upsert", "{\"properties\":[]}").andExpect(status().isBadRequest());
        importModel(pk, "merge", "{}").andExpect(status().isBadRequest());
    }

    /** 导入逐项错误与整体 detail 按请求语言本地化，中文与迁移前逐字相同（国际化 A）。 */
    @Test
    void importItemErrorsEnglish() throws Exception {
        String pk = createProduct();
        String body = "{\"properties\":[" + UA + "," + UA + "]}";
        for (String[] expected : new String[][]{
                {"zh-CN", "物模型导入失败，共 1 处错误，未做任何修改", "标识重复"},
                {"en", "Thing model import failed with 1 errors; nothing was changed", "Duplicate identifier"}}) {
            mvc.perform(put("/api/v1/products/{pk}/thing-model", pk).param("mode", "merge")
                            .header(HttpHeaders.AUTHORIZATION, auth).header(HttpHeaders.ACCEPT_LANGUAGE, expected[0])
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("THING_MODEL_IMPORT_INVALID"))
                    .andExpect(jsonPath("$.detail").value(expected[1]))
                    .andExpect(jsonPath("$.errors[0].identifier").value("Ua"))
                    .andExpect(jsonPath("$.errors[0].message").value(expected[2]));
        }
    }

    /** 单个属性的多条校验错误按语言连接成一句（中文「；」，英文「; 」）。 */
    @Test
    void propertyValidationErrorsJoinedPerLanguage() throws Exception {
        String pk = createProduct();
        String bad = "{\"identifier\":\"a\",\"name\":\" \",\"dataType\":\"FLOAT\"}";
        for (String[] expected : new String[][]{
                {"zh-CN", "名称不能为空；数据类型必须是 DOUBLE、INT、BOOL、TEXT、ENUM 之一"},
                {"en", "Name is required; Data type must be one of DOUBLE, INT, BOOL, TEXT, ENUM"}}) {
            mvc.perform(post("/api/v1/products/{pk}/properties", pk).header(HttpHeaders.AUTHORIZATION, auth)
                            .header(HttpHeaders.ACCEPT_LANGUAGE, expected[0])
                            .contentType(MediaType.APPLICATION_JSON).content(bad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PROPERTY"))
                    .andExpect(jsonPath("$.detail").value(expected[1]));
        }
    }

    private static String computed(String id, String expression) {
        return "{\"identifier\":\"" + id + "\",\"name\":\"计算\",\"dataType\":\"DOUBLE\",\"decimals\":1,\"expression\":\"" + expression + "\"}";
    }

    /** 计算字段（V0.5-C）：新增、改公式、来源不能改、被引用的不能删、导出再导入。 */
    @Test
    void computedPropertyLifecycle() throws Exception {
        String pk = createProduct();
        postProperty(pk, UA).andExpect(status().isCreated()).andExpect(jsonPath("$.expression").doesNotExist());
        postProperty(pk, MODE).andExpect(status().isCreated());
        postProperty(pk, computed("twice", "Ua * 2")).andExpect(status().isCreated()).andExpect(jsonPath("$.expression").value("Ua * 2"));

        postProperty(pk, computed("bad", "Ua ** 2")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PROPERTY")).andExpect(jsonPath("$.detail").value("公式第 5 个字符「*」有误"));
        postProperty(pk, computed("bad", "twice + mode + gone")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("公式不能引用计算字段：twice；公式不能使用文本测点：mode；公式用到的测点不存在：gone"));
        postProperty(pk, computed("bad", "Ua").replace("DOUBLE", "INT")).andExpect(status().isBadRequest());
        postProperty(pk, computed("bad", "Ua").replace("\"decimals\":1", "\"writable\":true")).andExpect(status().isBadRequest());

        putProperty(pk, "twice", computed("twice", "Ua * 3")).andExpect(status().isOk()).andExpect(jsonPath("$.expression").value("Ua * 3"));
        // 不带公式的旧调用方保持原公式
        putProperty(pk, "twice", "{\"name\":\"三倍\",\"dataType\":\"DOUBLE\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("三倍")).andExpect(jsonPath("$.expression").value("Ua * 3"));
        putProperty(pk, "Ua", computed("Ua", "1 + twice")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROPERTY_SOURCE_IMMUTABLE"));
        mvc.perform(delete("/api/v1/products/{pk}/properties/Ua", pk).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PROPERTY_IN_FORMULA"))
                .andExpect(jsonPath("$.detail").value("属性正被计算字段使用，不能删除：twice"));

        String other = createProduct();
        importModel(other, "replace", export(pk)).andExpect(status().isOk()).andExpect(jsonPath("$[2].expression").value("Ua * 3"));
        mvc.perform(delete("/api/v1/products/{pk}/properties/twice", pk).header(HttpHeaders.AUTHORIZATION, auth)).andExpect(status().isNoContent());
        mvc.perform(delete("/api/v1/products/{pk}/properties/Ua", pk).header(HttpHeaders.AUTHORIZATION, auth)).andExpect(status().isNoContent());
    }

    private ResultActions preview(String pk, String expression, String deviceKey) throws Exception {
        return mvc.perform(post("/api/v1/products/{pk}/formula-preview", pk).header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expression\":\"" + expression + "\",\"decimals\":1,\"deviceKey\":\"" + deviceKey + "\"}"));
    }

    /** 试算只用同一次上报的值，时刻更早的按没报处理；别的产品的设备查不到。 */
    @Test
    void previewUsesTheLatestReportOnly() throws Exception {
        String pk = createProduct();
        postProperty(pk, UA).andExpect(status().isCreated());
        postProperty(pk, UA.replace("Ua", "Ub")).andExpect(status().isCreated());
        String dk = JsonPath.read(mvc.perform(post("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, auth).contentType(MediaType.APPLICATION_JSON)
                .content("{\"productKey\":\"" + pk + "\",\"name\":\"试算设备\"}")).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.device.deviceKey");

        preview(pk, "Ua + Ub", dk).andExpect(status().isOk()).andExpect(jsonPath("$.ts").doesNotExist()).andExpect(jsonPath("$.value").doesNotExist());
        latest.update(dk, 1000L, java.util.Map.of("Ua", 1.5, "Ub", 2.0));
        preview(pk, "(Ua + Ub) / 2", dk).andExpect(status().isOk()).andExpect(jsonPath("$.value").value(1.8)).andExpect(jsonPath("$.inputs[1].value").value(2.0));
        latest.update(dk, 2000L, java.util.Map.of("Ua", 3.0));
        preview(pk, "Ua + Ub", dk).andExpect(status().isOk()).andExpect(jsonPath("$.ts").value(2000)).andExpect(jsonPath("$.value").doesNotExist())
                .andExpect(jsonPath("$.inputs[1].value").doesNotExist());
        preview(pk, "Ua +", dk).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("公式不完整"));
        preview(createProduct(), "Ua", dk).andExpect(status().isBadRequest());
        preview(pk, "Ua", "no-such-device").andExpect(status().isNotFound());
    }
}
