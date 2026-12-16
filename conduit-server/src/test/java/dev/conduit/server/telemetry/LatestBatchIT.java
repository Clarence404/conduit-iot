package dev.conduit.server.telemetry;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 多设备最新值 {@code POST /api/v1/telemetry/latest/batch}（V0.6-A spec 4.1，shadow 授权模式）：按物模型补名称、单位、小数位、
 * 类型与枚举文字；查不到的 Key（不存在、其他租户）一律进 missing 且无差别；模型外属性与无样本为 null（不补 0）；
 * 重复 Key 合并属性；200 项 / 16 个属性上限；Redis 不可用 503；只读成员可调用。
 * <p>每个测试用独立租户：产品「光伏逆变器（批量）」含 pac（DOUBLE kW 2 位）、eday（DOUBLE kWh 1 位）、st（ENUM 停止 / 运行），
 * 设备 inv1、inv2。
 */
class LatestBatchIT extends IntegrationTestBase {

    @Autowired
    PresenceStore presence;

    @MockitoSpyBean
    LatestValueStore latest;

    private long tenant;
    private String admin;
    private String productKey;
    private final List<String> deviceKeys = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("lbt-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '光伏逆变器（批量）')", tenant, productKey);
        insertProperty(productKey, "pac", "交流功率", "DOUBLE", "kW", null, null, 2, null);
        insertProperty(productKey, "eday", "日发电量", "DOUBLE", "kWh", null, null, 1, null);
        insertProperty(productKey, "st", "运行状态", "ENUM", null, null, null, null,
                "[{\"value\":0,\"label\":\"停止\"},{\"value\":1,\"label\":\"运行\"}]");
        device("inv1", "1号光伏阵列 逆变器1");
        device("inv2", "1号光伏阵列 逆变器2");
    }

    @AfterEach
    void cleanUp() {
        for (String dk : deviceKeys) {
            redis.delete(LatestValueStore.key(dk));
            redis.delete(PresenceStore.key(dk));
        }
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from product_property where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private void device(String label, String name) {
        jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, p.id, s.id, ?, ?, repeat('0', 64), repeat('0', 32), 'ENABLED' from product p, site s "
                        + "where p.product_key = ? and s.tenant_id = ? and s.is_default",
                tenant, key(label), name, productKey, tenant);
        deviceKeys.add(key(label));
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    private ResultActions batch(String token, String body) throws Exception {
        return mvc.perform(post("/api/v1/telemetry/latest/batch").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String item(String deviceKey, String... properties) {
        return "{\"deviceKey\":\"%s\",\"properties\":[%s]}".formatted(deviceKey,
                java.util.Arrays.stream(properties).map(p -> "\"" + p + "\"").collect(Collectors.joining(",")));
    }

    private static String items(String... items) {
        return "{\"items\":[" + String.join(",", items) + "]}";
    }

    @Test
    void returnsValuesWithModelMetadata() throws Exception {
        latest.update(key("inv1"), 1000, Map.of("pac", 41.37, "st", 1L));
        presence.apply(key("inv1"), true, 1000, "ip");

        batch(admin, items(item(key("inv1"), "pac", "st")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].deviceKey").value(key("inv1")))
                .andExpect(jsonPath("$.items[0].deviceName").value("1号光伏阵列 逆变器1"))
                .andExpect(jsonPath("$.items[0].online").value(true))
                .andExpect(jsonPath("$.items[0].values[0].identifier").value("pac"))
                .andExpect(jsonPath("$.items[0].values[0].name").value("交流功率"))
                .andExpect(jsonPath("$.items[0].values[0].value").value(41.37))
                .andExpect(jsonPath("$.items[0].values[0].ts").value(1000))
                .andExpect(jsonPath("$.items[0].values[0].unit").value("kW"))
                .andExpect(jsonPath("$.items[0].values[0].decimals").value(2))
                .andExpect(jsonPath("$.items[0].values[0].type").value("DOUBLE"))
                .andExpect(jsonPath("$.items[0].values[0].enumLabel").value(nullValue()))
                .andExpect(jsonPath("$.items[0].values[1].identifier").value("st"))
                .andExpect(jsonPath("$.items[0].values[1].type").value("ENUM"))
                .andExpect(jsonPath("$.items[0].values[1].value").value(1))
                .andExpect(jsonPath("$.items[0].values[1].enumLabel").value("运行"))
                .andExpect(jsonPath("$.missing.length()").value(0));
        // 没有在线状态记录的设备为离线
        batch(admin, items(item(key("inv2"), "pac"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].online").value(false));
    }

    @Test
    void missingIsIndistinguishable() throws Exception {
        TestDevice foreign = createDevice(createTenant("lbt-"), "ENABLED");
        latest.update(foreign.deviceKey(), 1000, Map.of("pac", 1.0));
        try {
            String body = batch(admin, items(item("no-such-device", "pac"), item(key("inv1"), "pac"),
                    item(foreign.deviceKey(), "pac")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].deviceKey").value(key("inv1")))
                    .andExpect(jsonPath("$.missing", contains("no-such-device", foreign.deviceKey())))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            // 其他租户设备的值不出现在响应的任何位置
            assertThat(body).doesNotContain("\"value\":1.0");
        } finally {
            redis.delete(LatestValueStore.key(foreign.deviceKey()));
        }
    }

    @Test
    void propertyOutsideModelReturnsRawValueAndIdentifierAsName() throws Exception {
        latest.update(key("inv1"), 1000, Map.of("zz", 3.0));

        // 模型外的属性：照常返回 Redis 原值与时间（同单台 /latest），元数据为 null，名称取标识
        batch(admin, items(item(key("inv1"), "zz", "yy"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].values[0].identifier").value("zz"))
                .andExpect(jsonPath("$.items[0].values[0].name").value("zz"))
                .andExpect(jsonPath("$.items[0].values[0].value").value(3.0))
                .andExpect(jsonPath("$.items[0].values[0].ts").value(1000))
                .andExpect(jsonPath("$.items[0].values[0].unit").value(nullValue()))
                .andExpect(jsonPath("$.items[0].values[0].decimals").value(nullValue()))
                .andExpect(jsonPath("$.items[0].values[0].type").value(nullValue()))
                .andExpect(jsonPath("$.items[0].values[0].enumLabel").value(nullValue()))
                // 模型外且无样本：null，不补 0
                .andExpect(jsonPath("$.items[0].values[1].name").value("yy"))
                .andExpect(jsonPath("$.items[0].values[1].value").value(nullValue()))
                .andExpect(jsonPath("$.items[0].values[1].ts").value(nullValue()));

        // 没有物模型的产品：同样返回原值
        TestDevice bare = createDevice(tenant, "ENABLED");
        deviceKeys.add(bare.deviceKey());
        latest.update(bare.deviceKey(), 2000, Map.of("Ua", 220.5));
        batch(admin, items(item(bare.deviceKey(), "Ua"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].values[0].name").value("Ua"))
                .andExpect(jsonPath("$.items[0].values[0].value").value(220.5))
                .andExpect(jsonPath("$.items[0].values[0].type").value(nullValue()));
    }

    @Test
    void noSampleIsNullNotZero() throws Exception {
        latest.update(key("inv1"), 1000, Map.of("pac", 0.0));

        batch(admin, items(item(key("inv1"), "pac", "eday"))).andExpect(status().isOk())
                // 0 是有效值，原样返回
                .andExpect(jsonPath("$.items[0].values[0].value").value(0.0))
                .andExpect(jsonPath("$.items[0].values[0].ts").value(1000))
                // 有模型但无样本：null，不补 0
                .andExpect(jsonPath("$.items[0].values[1].identifier").value("eday"))
                .andExpect(jsonPath("$.items[0].values[1].name").value("日发电量"))
                .andExpect(jsonPath("$.items[0].values[1].unit").value("kWh"))
                .andExpect(jsonPath("$.items[0].values[1].value").value(nullValue()))
                .andExpect(jsonPath("$.items[0].values[1].ts").value(nullValue()));
    }

    @Test
    void duplicateDeviceKeysMerged() throws Exception {
        batch(admin, items(item(key("inv1"), "pac"), item(key("inv2"), "pac"), item(key("inv1"), "st", "pac")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].deviceKey").value(key("inv1")))
                .andExpect(jsonPath("$.items[0].values[*].identifier", contains("pac", "st")))
                .andExpect(jsonPath("$.items[1].deviceKey").value(key("inv2")));
        // 同一个不存在的 Key 重复出现，missing 中只出现一次
        batch(admin, items(item("no-such-device", "pac"), item("no-such-device", "st")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.missing", contains("no-such-device")));
    }

    @Test
    void limitsEnforced() throws Exception {
        String[] max = IntStream.range(0, 200).mapToObj(i -> item("no-such-" + i, "pac")).toArray(String[]::new);
        batch(admin, items(max)).andExpect(status().isOk()).andExpect(jsonPath("$.missing.length()").value(200));
        String[] over = IntStream.range(0, 201).mapToObj(i -> item("no-such-" + i, "pac")).toArray(String[]::new);
        batch(admin, items(over)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_ITEMS"));

        String[] sixteen = IntStream.range(0, 16).mapToObj(i -> "p" + i).toArray(String[]::new);
        batch(admin, items(item(key("inv1"), sixteen))).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].values.length()").value(16));
        String[] seventeen = IntStream.range(0, 17).mapToObj(i -> "p" + i).toArray(String[]::new);
        batch(admin, items(item(key("inv1"), seventeen))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_PROPERTIES"));

        // 非法标识、空 items、空 properties、缺 deviceKey
        batch(admin, items(item(key("inv1"), "1pac"))).andExpect(status().isBadRequest());
        batch(admin, items(item(key("inv1"), "pac;drop"))).andExpect(status().isBadRequest());
        batch(admin, items()).andExpect(status().isBadRequest());
        batch(admin, items(item(key("inv1")))).andExpect(status().isBadRequest());
        batch(admin, "{\"items\":[{\"properties\":[\"pac\"]}]}").andExpect(status().isBadRequest());
        // deviceKey 空白或超过 32 个字符：400 INVALID_REQUEST（32 个字符照常查询，查不到进 missing）
        batch(admin, items(item("   ", "pac"))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        batch(admin, items(item("k".repeat(33), "pac"))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        batch(admin, items(item("k".repeat(32), "pac"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.missing", contains("k".repeat(32))));
        // 拼错的字段不能被静默当作空：400 UNKNOWN_FIELD
        batch(admin, "{\"items\":[{\"deviceKey\":\"%s\",\"propertes\":[\"pac\"]}]}".formatted(key("inv1")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        batch(admin, "{\"itemz\":[]}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
    }

    @Test
    void redisDownIs503() throws Exception {
        doThrow(new RedisConnectionFailureException("redis down")).when(latest).getMany(anyList());

        batch(admin, items(item(key("inv1"), "pac"))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("LATEST_UNAVAILABLE"));
    }

    @Test
    void shadowViewerAllowed() throws Exception {
        String viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        latest.update(key("inv1"), 1000, Map.of("pac", 12.5));

        String body = batch(viewer, items(item(key("inv1"), "pac"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(JsonPath.<Double>read(body, "$.items[0].values[0].value")).isEqualTo(12.5);
    }
}
