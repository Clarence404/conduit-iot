package dev.conduit.server.alarm;

import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Duration;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 规则缓存与设备映射缓存（V0.5-B spec 6.2）：规则改动在两个轮询周期内可见、删除后消失、适用规则的过滤（类型、启用、
 * 范围、属性仍在物模型中）、设备映射缓存读库失败时抛出而不返回空、按设备失效后反映站点变更。轮询间隔调为 1 秒。
 */
@SpringBootTest(properties = "conduit.alarm.rule-poll=1s")
class AlarmRuleCacheIT extends IntegrationTestBase {

    @Autowired
    AlarmRuleCache cache;
    @Autowired
    DeviceScopeCache scopes;

    private long insertRule(long tenant, long productId, String name, String type, String params, String scopeCols,
                            Object scopeValue) {
        return jdbc.queryForObject("insert into alarm_rule (tenant_id, product_id, name, type, severity, params"
                + scopeCols + ") values (?, ?, ?, ?, 'MAJOR', ?::jsonb" + (scopeValue == null ? "" : ", ?") + ") returning id",
                Long.class, scopeValue == null ? new Object[]{tenant, productId, name, type, params}
                        : new Object[]{tenant, productId, name, type, params, scopeValue});
    }

    private long productId(String productKey) {
        return jdbc.queryForObject("select id from product where product_key = ?", Long.class, productKey);
    }

    private static final String THRESHOLD = "{\"property\":\"oilTemp\",\"op\":\"GT\",\"value\":90,\"durationMinutes\":0}";

    private DeviceScope scopeOf(long tenant, TestDevice d) {
        return scopes.of(tenant, d.deviceKey());
    }

    @Test
    void ruleChangeVisibleWithinTwoPolls() {
        long tenant = createTenant("rc");
        TestDevice d = createDevice(tenant, "ENABLED");
        defineProperty(d.productKey(), "oilTemp", "DOUBLE", 0.0, 200.0);
        long rule = insertRule(tenant, productId(d.productKey()), "油温", "THRESHOLD", THRESHOLD, "", null);
        DeviceScope scope = scopeOf(tenant, d);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(cache.applicable(tenant, d.productKey(), scope, RuleType.THRESHOLD)).extracting(AlarmRule::id)
                        .containsExactly(rule));
        assertThat(cache.get(tenant, rule)).map(AlarmRule::version).contains(1L);
        // 不带租户的全局索引（处理器的 configVersion 只拿到规则 id）
        assertThat(cache.byId(rule)).map(AlarmRule::version).contains(1L);

        jdbc.update("update alarm_rule set name = '油温过高', version = version + 1, updated_at = now() where id = ?", rule);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(cache.get(tenant, rule)).map(AlarmRule::version).contains(2L));
        assertThat(cache.get(tenant, rule).orElseThrow().name()).isEqualTo("油温过高");

        // 停用：applicable 不含，get 仍返回（调用方自己检查 enabled）
        jdbc.update("update alarm_rule set enabled = false, version = version + 1, updated_at = now() where id = ?", rule);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(cache.applicable(tenant, d.productKey(), scope, RuleType.THRESHOLD)).isEmpty());
        assertThat(cache.get(tenant, rule)).map(AlarmRule::enabled).contains(false);
    }

    @Test
    void deletedRuleDisappears() {
        long tenant = createTenant("rc");
        TestDevice d = createDevice(tenant, "ENABLED");
        long rule = insertRule(tenant, productId(d.productKey()), "离线", "OFFLINE", "{\"offlineMinutes\":5}", "", null);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(cache.get(tenant, rule)).isPresent());
        jdbc.update("delete from alarm_rule where id = ?", rule);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(cache.get(tenant, rule)).isEqualTo(Optional.empty()));
        assertThat(cache.byId(rule)).isEmpty();
    }

    @Test
    void applicableFiltersByTypeScopeAndProperty() {
        long tenant = createTenant("rc");
        TestDevice d = createDevice(tenant, "ENABLED");
        defineProperty(d.productKey(), "oilTemp", "DOUBLE", 0.0, 200.0);
        long product = productId(d.productKey());
        long otherSite = jdbc.queryForObject("""
                insert into site (tenant_id, project_id, code, name)
                select tenant_id, id, 'other', '其他站点' from project where tenant_id = ? and is_default returning id
                """, Long.class, tenant);
        long all = insertRule(tenant, product, "全产品", "THRESHOLD", THRESHOLD, "", null);
        long here = insertRule(tenant, product, "本站点", "THRESHOLD", THRESHOLD, ", scope_site_id",
                jdbc.queryForObject("select site_id from device where device_key = ?", Long.class, d.deviceKey()));
        long elsewhere = insertRule(tenant, product, "别的站点", "THRESHOLD", THRESHOLD, ", scope_site_id", otherSite);
        long inProject = insertRule(tenant, product, "本项目", "THRESHOLD", THRESHOLD, ", scope_project_id",
                jdbc.queryForObject("select id from project where tenant_id = ? and is_default", Long.class, tenant));
        long offline = insertRule(tenant, product, "离线", "OFFLINE", "{\"offlineMinutes\":5}", "", null);
        long ghost = insertRule(tenant, product, "幽灵属性", "THRESHOLD",
                THRESHOLD.replace("oilTemp", "ghost"), "", null);
        cache.refreshNow();

        DeviceScope scope = scopeOf(tenant, d);
        assertThat(cache.applicable(tenant, d.productKey(), scope, RuleType.THRESHOLD)).extracting(AlarmRule::id)
                .containsExactlyInAnyOrder(all, here, inProject)
                .doesNotContain(elsewhere, ghost);
        assertThat(cache.applicable(tenant, d.productKey(), scope, RuleType.OFFLINE)).extracting(AlarmRule::id)
                .containsExactly(offline);
        assertThat(cache.applicable(tenant, d.productKey(), scope, RuleType.DAILY)).isEmpty();
        assertThat(cache.applicable(tenant + 1_000_000, d.productKey(), scope, RuleType.THRESHOLD)).isEmpty();
        assertThat(cache.applicable(tenant, "no-such-product", scope, RuleType.THRESHOLD)).isEmpty();
    }

    @Test
    void deviceScopeCacheThrowsWhenDatabaseDown() {
        DeviceScopeMapper broken = mock(DeviceScopeMapper.class);
        when(broken.find("dk")).thenThrow(new DataAccessResourceFailureException("db down"));
        DeviceScopeCache cache = new DeviceScopeCache(broken, AlarmProperties.defaults());
        assertThatThrownBy(() -> cache.of(1L, "dk")).isInstanceOf(DataAccessResourceFailureException.class);
        // 设备确实不存在才返回 null
        TestDevice d = createDevice(createTenant("rc"), "ENABLED");
        assertThat(scopes.of(d.tenantId(), "no-such-device")).isNull();
        assertThat(scopes.of(d.tenantId(), d.deviceKey())).isNotNull();
    }

    @Test
    void invalidateReflectsSiteChange() {
        long tenant = createTenant("rc");
        TestDevice d = createDevice(tenant, "ENABLED");
        DeviceScope before = scopeOf(tenant, d);
        assertThat(before.zone()).isEqualTo(ZoneId.of("Asia/Shanghai"));
        long project = jdbc.queryForObject("select id from project where tenant_id = ? and is_default", Long.class, tenant);
        long site2 = jdbc.queryForObject("""
                insert into site (tenant_id, project_id, code, name, timezone) values (?, ?, 'tokyo', '东京站', 'Asia/Tokyo')
                returning id
                """, Long.class, tenant, project);
        jdbc.update("update device set site_id = ? where device_key = ?", site2, d.deviceKey());

        assertThat(scopeOf(tenant, d).siteId()).isEqualTo(before.siteId());
        scopes.invalidate(d.deviceKey());
        DeviceScope after = scopeOf(tenant, d);
        assertThat(after.siteId()).isEqualTo(site2);
        assertThat(after.zone()).isEqualTo(ZoneId.of("Asia/Tokyo"));
        assertThat(after.projectId()).isEqualTo(project);
        // 另一租户按同一 deviceKey 取不到
        assertThat(scopes.of(createTenant("rc"), d.deviceKey())).isNull();
    }
}
