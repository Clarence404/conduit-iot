package dev.conduit.server.device;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.alarm.DeviceScopeCache;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批量调整设备归属 {@code POST /api/v1/devices/assignment/batch}（V0.6-A spec 3.4，shadow 授权模式）：全有或全无、
 * 已在目标位置计为未变化、资产须属于目标站点、200 台上限（去重后计数）、请求体严格读取、只读用户 403、不涉及网关绑定、
 * 批量请求之间按 id 升序加锁不死锁、日志不列 Key。
 * <p>每个测试用独立租户：项目 P（站点 S1 含资产 B、站点 S2 含资产 A）。
 */
@ExtendWith(OutputCaptureExtension.class)
class DeviceAssignmentBatchIT extends IntegrationTestBase {

    private static final String PATH = "/api/v1/devices/assignment/batch";

    @Autowired
    DeviceScopeCache scopeCache;

    private long tenant;
    private String admin;
    private String productKey;
    private String s1;
    private long s1Id;
    private String s2;
    private long s2Id;
    private String assetA;
    private long assetAId;
    private String assetB;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("dab-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '批量归属产品')", tenant, productKey);
        long project = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '西北光伏示范电站') returning id",
                Long.class, tenant, unique("p"));
        s1 = unique("s");
        s2 = unique("s");
        s1Id = site(project, s1, "西北光伏东区");
        s2Id = site(project, s2, "西北光伏西区");
        assetA = unique("a");
        assetB = unique("a");
        assetAId = jdbc.queryForObject("insert into asset (tenant_id, site_id, code, name) values (?, ?, ?, '西区主设备组') returning id",
                Long.class, tenant, s2Id, assetA);
        jdbc.update("insert into asset (tenant_id, site_id, code, name) values (?, ?, ?, '东区设备区')", tenant, s1Id, assetB);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from asset where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private long site(long project, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, project, code, name);
    }

    private String device(long site, Long asset, String label, String status) {
        String key = key(label);
        jdbc.update("insert into device (tenant_id, product_id, site_id, asset_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, ?, ?, ?, ?, repeat('0', 64), repeat('0', 32), ? from product where product_key = ?",
                tenant, site, asset, key, "设备 " + label, status, productKey);
        return key;
    }

    /** 一条语句建 n 台启用设备（Key 为 {前缀}-0000 起），挂在站点 S1。 */
    private List<String> devices(String prefix, int n) {
        jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, p.id, ?, ? || '-' || lpad(g::text, 4, '0'), '批量设备 ' || g, repeat('0', 64), repeat('0', 32), 'ENABLED' "
                        + "from product p, generate_series(0, ? - 1) g where p.product_key = ?",
                tenant, s1Id, key(prefix), n, productKey);
        return IntStream.range(0, n).mapToObj(i -> key(prefix) + "-" + String.format("%04d", i)).toList();
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    private ResultActions assign(String token, List<String> keys, String siteCode, String assetCode) throws Exception {
        StringBuilder body = new StringBuilder("{\"deviceKeys\":[");
        for (int i = 0; i < keys.size(); i++) {
            body.append(i == 0 ? "" : ",").append('"').append(keys.get(i)).append('"');
        }
        body.append("],\"siteCode\":").append(siteCode == null ? "null" : "\"" + siteCode + "\"")
                .append(",\"assetCode\":").append(assetCode == null ? "null" : "\"" + assetCode + "\"").append('}');
        return mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body.toString()));
    }

    private Map<String, Object> placement(String deviceKey) {
        return jdbc.queryForMap("select site_id, asset_id, gateway_device_id from device where device_key = ?", deviceKey);
    }

    @Test
    void movesAllAndCountsUnchanged() throws Exception {
        String d1 = device(s1Id, null, "d1", "ENABLED");
        String d2 = device(s1Id, null, "d2", "DISABLED");
        String d3 = device(s2Id, assetAId, "d3", "ENABLED");
        assign(admin, List.of(d1, d2, d3), s2, assetA).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(2)).andExpect(jsonPath("$.unchanged").value(1));
        for (String k : List.of(d1, d2, d3)) {
            assertThat(placement(k)).containsEntry("site_id", s2Id).containsEntry("asset_id", assetAId);
        }
        // 只给站点：挂在站点、不挂资产
        assign(admin, List.of(d1, d3), s2, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(2)).andExpect(jsonPath("$.unchanged").value(0));
        assertThat(placement(d1)).containsEntry("site_id", s2Id).containsEntry("asset_id", null);
        assertThat(placement(d2)).containsEntry("asset_id", assetAId);
    }

    @Test
    void retiredDeviceRollsBackAll() throws Exception {
        String d1 = device(s1Id, null, "d1", "ENABLED");
        String r1 = device(s1Id, null, "r1", "RETIRED");
        String body = assign(admin, List.of(d1, r1), s2, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ASSIGNMENT_INVALID"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Map<String, Object>> errors = JsonPath.read(body, "$.errors");
        assertThat(errors).containsExactly(Map.of("deviceKey", r1, "code", "DEVICE_RETIRED"));
        assertThat(placement(d1)).containsEntry("site_id", s1Id);
        assertThat(placement(r1)).containsEntry("site_id", s1Id);
        // 不存在的 Key 与退役设备一并列出（按请求顺序），仍无一改变
        String missing = key("no-such");
        body = assign(admin, List.of(missing, d1, r1), s2, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ASSIGNMENT_INVALID"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        errors = JsonPath.read(body, "$.errors");
        assertThat(errors).containsExactly(Map.of("deviceKey", missing, "code", "DEVICE_NOT_FOUND"),
                Map.of("deviceKey", r1, "code", "DEVICE_RETIRED"));
        assertThat(placement(d1)).containsEntry("site_id", s1Id);
    }

    @Test
    void assetNotInSiteRejected() throws Exception {
        String d1 = device(s1Id, null, "d1", "ENABLED");
        assign(admin, List.of(d1), s2, assetB).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ASSET_NOT_IN_SITE"));
        assign(admin, List.of(d1), "no-such-site", null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SITE_NOT_FOUND"));
        assign(admin, List.of(d1), s2, "no-such-asset").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ASSET_NOT_FOUND"));
        // 字段校验
        assign(admin, List.of(), s2, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        assign(admin, List.of(d1), null, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        assertThat(placement(d1)).containsEntry("site_id", s1Id).containsEntry("asset_id", null);
    }

    @Test
    void twoHundredAllowedTwoHundredOneRejected() throws Exception {
        List<String> keys = devices("bulk", 201);
        assign(admin, keys, s2, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_DEVICES"));
        assertThat(jdbc.queryForObject("select count(*) from device where tenant_id = ? and site_id = ?",
                Integer.class, tenant, s2Id)).isZero();
        // 200 台加一个重复 Key：去重后 200，放行
        List<String> twoHundred = new ArrayList<>(keys.subList(0, 200));
        twoHundred.add(keys.get(0));
        assign(admin, twoHundred, s2, assetA).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(200)).andExpect(jsonPath("$.unchanged").value(0));
        assertThat(jdbc.queryForObject("select count(*) from device where tenant_id = ? and site_id = ? and asset_id = ?",
                Integer.class, tenant, s2Id, assetAId)).isEqualTo(200);
    }

    @Test
    void duplicatesCountedOnce() throws Exception {
        String d1 = device(s1Id, null, "d1", "ENABLED");
        String d2 = device(s2Id, null, "d2", "ENABLED");
        assign(admin, List.of(d1, d1, d2, d2, d1), s2, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(1)).andExpect(jsonPath("$.unchanged").value(1));
        assertThat(placement(d1)).containsEntry("site_id", s2Id);
    }

    @Test
    void gatewayAndChildMoveIndependently() throws Exception {
        // V25 演示数据：华东电力运维的 demo-gw-01 及其子设备（三相电表）；测试结束恢复原归属
        long hd = jdbc.queryForObject("select id from tenant where code = 'huadong-power'", Long.class);
        Map<String, Object> gw = jdbc.queryForMap("select id, site_id, asset_id from device where device_key = 'demo-gw-01'");
        long gwId = ((Number) gw.get("id")).longValue();
        Map<String, Object> child = jdbc.queryForMap("select device_key, site_id, asset_id from device "
                + "where gateway_device_id = ? order by device_key limit 1", gwId);
        String childKey = (String) child.get("device_key");
        long target = jdbc.queryForObject("select id from site where tenant_id = ? and id <> ? order by id limit 1",
                Long.class, hd, gw.get("site_id"));
        String targetCode = jdbc.queryForObject("select code from site where id = ?", String.class, target);
        String username = createUser(hd, Roles.TENANT_ADMIN, false);
        try {
            String hdAdmin = bearer(login(username, TEST_PASSWORD));
            assign(hdAdmin, List.of("demo-gw-01"), targetCode, null).andExpect(status().isOk())
                    .andExpect(jsonPath("$.changed").value(1));
            assertThat(placement("demo-gw-01")).containsEntry("site_id", target).containsEntry("gateway_device_id", null);
            // 网关搬走，子设备站点与绑定都不变
            assertThat(placement(childKey)).containsEntry("site_id", child.get("site_id"))
                    .containsEntry("gateway_device_id", gwId);
            // 子设备搬走，绑定不变（可与网关不在同一站点）
            long childTarget = ((Number) gw.get("site_id")).longValue();
            String childTargetCode = jdbc.queryForObject("select code from site where id = ?", String.class, childTarget);
            if (childTarget == ((Number) child.get("site_id")).longValue()) {
                childTargetCode = targetCode;
                childTarget = target;
            }
            assign(hdAdmin, List.of(childKey), childTargetCode, null).andExpect(status().isOk())
                    .andExpect(jsonPath("$.changed").value(1));
            assertThat(placement(childKey)).containsEntry("site_id", childTarget).containsEntry("gateway_device_id", gwId);
        } finally {
            jdbc.update("update device set site_id = ?, asset_id = ? where id = ?", gw.get("site_id"), gw.get("asset_id"), gwId);
            jdbc.update("update device set site_id = ?, asset_id = ? where device_key = ?",
                    child.get("site_id"), child.get("asset_id"), childKey);
            // 直接写库恢复，告警范围映射缓存须一并失效，否则后续测试会读到搬动后的站点
            scopeCache.invalidate("demo-gw-01");
            scopeCache.invalidate(childKey);
            jdbc.update("delete from app_user where username = ?", username);
        }
    }

    @Test
    void unknownFieldRejected() throws Exception {
        String d1 = device(s2Id, assetAId, "d1", "ENABLED");
        // 拼错的 assetCode 不能被忽略而把设备挂回站点
        mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceKeys\":[\"%s\"],\"siteCode\":\"%s\",\"assetcode\":\"%s\"}".formatted(d1, s2, assetA)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        assertThat(placement(d1)).containsEntry("site_id", s2Id).containsEntry("asset_id", assetAId);
        // 字段类型不符
        mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceKeys\":\"%s\",\"siteCode\":\"%s\"}".formatted(d1, s2)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void shadowViewerGets403() throws Exception {
        String d1 = device(s1Id, null, "d1", "ENABLED");
        String viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        assign(viewer, List.of(d1), s2, null).andExpect(status().isForbidden());
        assertThat(placement(d1)).containsEntry("site_id", s1Id);
    }

    @Test
    void overlappingConcurrentRequestsDoNotDeadlock() throws Exception {
        List<String> keys = devices("race", 75);
        List<String> first = keys.subList(0, 50);
        List<String> second = new ArrayList<>(keys.subList(25, 75));
        Collections.reverse(second);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 3; round++) {
                String targetA = round % 2 == 0 ? s2 : s1;
                String targetB = round % 2 == 0 ? s1 : s2;
                Future<Integer> a = pool.submit(() -> assign(admin, first, targetA, null).andReturn().getResponse().getStatus());
                Future<Integer> b = pool.submit(() -> assign(admin, second, targetB, null).andReturn().getResponse().getStatus());
                assertThat(a.get(10, TimeUnit.SECONDS)).isEqualTo(200);
                assertThat(b.get(10, TimeUnit.SECONDS)).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void logLineHasNoDeviceKeys(CapturedOutput output) throws Exception {
        String d1 = device(s1Id, null, "logd1", "ENABLED");
        String d2 = device(s1Id, null, "logd2", "ENABLED");
        assign(admin, List.of(d1, d2), s2, assetA).andExpect(status().isOk());
        assertThat(output).contains("Batch device assignment").contains("site=" + s2).contains("asset=" + assetA);
        assertThat(output.getAll()).doesNotContain(d1).doesNotContain(d2);
    }
}
