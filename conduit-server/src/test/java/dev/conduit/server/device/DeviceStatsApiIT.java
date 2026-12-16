package dev.conduit.server.device;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 范围设备统计 {@code GET /api/v1/device-stats}（V0.6-A spec 4.2，shadow 授权模式）：按项目 / 站点 / 资产统计总数、启用、停用、
 * 退役与在线 / 离线；在线只算启用设备（停用、退役设备即使 Redis 里在线也不计），离线 = 启用 − 在线；Redis 不可用时两者为 null；
 * 范围超过上限 400（本测试把上限调为 3）；范围参数同设备列表的校验。
 * <p>每个测试用独立租户：项目 P 下站点 S1（e1 启用在线、e2 启用离线、d1 停用但在线）、站点 S2（r1 退役但在线、
 * e3 启用在线、挂在资产 X 上）。全租户 5 台，超过上限。
 */
@SpringBootTest(properties = "conduit.device-stats.max-devices=3")
class DeviceStatsApiIT extends IntegrationTestBase {

    @MockitoSpyBean
    PresenceStore presence;

    private long tenant;
    private String admin;
    private String productKey;
    private String project;
    private String s1;
    private String s2;
    private String assetX;
    private final List<String> deviceKeys = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("dst-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '统计产品')", tenant, productKey);
        project = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '西北光伏示范电站') returning id",
                Long.class, tenant, project);
        s1 = unique("s");
        s2 = unique("s");
        long s1Id = site(projectId, s1, "西北光伏东区");
        long s2Id = site(projectId, s2, "西北光伏西区");
        assetX = unique("a");
        long xId = jdbc.queryForObject("insert into asset (tenant_id, site_id, code, name) values (?, ?, ?, '西区设备区') returning id",
                Long.class, tenant, s2Id, assetX);
        device(s1Id, null, "e1", "ENABLED", true);
        device(s1Id, null, "e2", "ENABLED", false);
        device(s1Id, null, "d1", "DISABLED", true);
        device(s2Id, null, "r1", "RETIRED", true);
        device(s2Id, xId, "e3", "ENABLED", true);
    }

    @AfterEach
    void cleanUp() {
        deviceKeys.forEach(dk -> redis.delete(PresenceStore.key(dk)));
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from asset where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private long site(long projectId, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, projectId, code, name);
    }

    private void device(long site, Long asset, String label, String status, boolean online) {
        jdbc.update("insert into device (tenant_id, product_id, site_id, asset_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, ?, ?, ?, ?, repeat('0', 64), repeat('0', 32), ? from product where product_key = ?",
                tenant, site, asset, key(label), "设备 " + label, status, productKey);
        deviceKeys.add(key(label));
        if (online) {
            presence.apply(key(label), true, 1000, "ip");
        }
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    private ResultActions stats(String... kv) throws Exception {
        var req = get("/api/v1/device-stats").header(HttpHeaders.AUTHORIZATION, admin);
        for (int i = 0; i < kv.length; i += 2) {
            req.param(kv[i], kv[i + 1]);
        }
        return mvc.perform(req);
    }

    @Test
    void countsByScopeExcludeRetiredFromOnline() throws Exception {
        stats("siteCode", s1).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3)).andExpect(jsonPath("$.enabled").value(2))
                .andExpect(jsonPath("$.disabled").value(1)).andExpect(jsonPath("$.retired").value(0))
                // d1 停用但 Redis 在线：不计入在线
                .andExpect(jsonPath("$.online").value(1)).andExpect(jsonPath("$.offline").value(1));
        stats("siteCode", s2).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.enabled").value(1))
                .andExpect(jsonPath("$.disabled").value(0)).andExpect(jsonPath("$.retired").value(1))
                // r1 退役但 Redis 在线：不计入在线，也不计入离线
                .andExpect(jsonPath("$.online").value(1)).andExpect(jsonPath("$.offline").value(0));
        stats("assetCode", assetX).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.online").value(1));
        // 空范围：全是 0（不是 null）
        String empty = unique("a");
        jdbc.update("insert into asset (tenant_id, site_id, code, name) select tenant_id, id, ?, '空设备区' from site "
                + "where tenant_id = ? and code = ?", empty, tenant, s1);
        stats("assetCode", empty).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.online").value(0))
                .andExpect(jsonPath("$.offline").value(0));
    }

    @Test
    void redisDownGivesNullOnline() throws Exception {
        doThrow(new RedisConnectionFailureException("redis down")).when(presence).getAll(anyList());

        stats("siteCode", s1).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3)).andExpect(jsonPath("$.enabled").value(2))
                .andExpect(jsonPath("$.online").value(nullValue())).andExpect(jsonPath("$.offline").value(nullValue()));
    }

    @Test
    void scopeTooLargeRejected() throws Exception {
        stats().andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SCOPE_TOO_LARGE"));
        stats("projectCode", project).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SCOPE_TOO_LARGE"));
        // 恰好等于上限的范围照常统计
        stats("siteCode", s1).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(3));
    }

    @Test
    void invalidFilterRejected() throws Exception {
        stats("siteCode", s1, "assetCode", assetX).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        stats("siteCode", "no-such-site").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ORGANIZATION_NOT_FOUND"));
    }
}
