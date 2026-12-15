package dev.conduit.server.device.gateway;

import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V25 网关演示数据（V0.4-D spec 10）：华东电力有网关产品「配电房网关」（GATEWAY、无属性）与两台网关，
 * 「三相电表（华东）」按设备 Key 排序第 1～8 台绑 demo-gw-01、第 9～16 台绑 demo-gw-02、最后 4 台保持直连；重复执行不重复插入、不改绑定；
 * 已有人工绑定的电表不被覆盖，也不顺延占用下一台。
 */
class GatewayDemoSeedIT extends IntegrationTestBase {

    private static final String GATEWAY_PRODUCT_KEY = "gwhd3p8x2k7m5q1n";
    private static final List<String> GATEWAYS = List.of("demo-gw-01", "demo-gw-02");

    @Test
    void huadongHasGatewayProductTwoGatewaysAndSixteenBoundMeters() {
        Map<String, Object> product = jdbc.queryForMap("""
                select p.* from product p join tenant t on t.id = p.tenant_id
                where t.code = 'huadong-power' and p.name = '配电房网关'
                """);
        assertThat(product.get("product_key")).isEqualTo(GATEWAY_PRODUCT_KEY);
        assertThat(product.get("node_type")).isEqualTo("GATEWAY");
        assertThat(jdbc.queryForObject("select count(*) from product_property where product_id = ?", Integer.class,
                product.get("id"))).isZero();

        for (int i = 0; i < GATEWAYS.size(); i++) {
            Map<String, Object> gw = jdbc.queryForMap("select * from device where device_key = ?", GATEWAYS.get(i));
            assertThat(gw.get("product_id")).isEqualTo(product.get("id"));
            assertThat(gw.get("status")).isEqualTo("ENABLED");
            assertThat(gw.get("secret_hash")).isEqualTo("0".repeat(64));
            assertThat(gw.get("gateway_device_id")).isNull();
            assertThat(jdbc.queryForObject("select code from site where id = ?", String.class, gw.get("site_id")))
                    .isEqualTo("demo-site-" + (i + 1));
        }

        List<String> meters = meterKeys();
        assertThat(meters).hasSize(20);
        assertThat(childrenOf("demo-gw-01")).containsExactlyElementsOf(meters.subList(0, 8));
        assertThat(childrenOf("demo-gw-02")).containsExactlyElementsOf(meters.subList(8, 16));
        // spec 10：最后 4 台电表保持直连作对照
        for (String direct : meters.subList(16, 20)) {
            assertThat(jdbc.queryForObject("select gateway_device_id from device where device_key = ?", Long.class,
                    direct)).isNull();
        }
    }

    @Test
    void reRunningTheSeedChangesNothing() throws IOException {
        Integer devices = jdbc.queryForObject("select count(*) from device", Integer.class);
        Integer products = jdbc.queryForObject("select count(*) from product", Integer.class);
        List<String> gw1 = childrenOf("demo-gw-01");
        List<String> gw2 = childrenOf("demo-gw-02");

        jdbc.execute(seedSql());

        assertThat(jdbc.queryForObject("select count(*) from device", Integer.class)).isEqualTo(devices);
        assertThat(jdbc.queryForObject("select count(*) from product", Integer.class)).isEqualTo(products);
        assertThat(childrenOf("demo-gw-01")).isEqualTo(gw1);
        assertThat(childrenOf("demo-gw-02")).isEqualTo(gw2);
    }

    @Test
    void manualBindingsAreNotOverwritten() throws IOException {
        List<String> meters = meterKeys();
        String manualMeter = meters.get(2);
        String manualGateway = unique("manual-gw");
        long tenant = jdbc.queryForObject("select id from tenant where code = 'huadong-power'", Long.class);
        try {
            // 删掉演示网关（子设备随 on delete set null 回到直连），把第 3 台电表人工绑到另一台网关，再重放种子
            jdbc.update("delete from device where device_key in ('demo-gw-01', 'demo-gw-02')");
            jdbc.update("""
                    insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt)
                    select ?, p.id, (select s.id from site s where s.tenant_id = ? and s.is_default), ?, '人工网关',
                           repeat('1', 64), repeat('1', 32)
                    from product p where p.product_key = ?
                    """, tenant, tenant, manualGateway, GATEWAY_PRODUCT_KEY);
            jdbc.update("update device set gateway_device_id = (select id from device where device_key = ?) "
                    + "where device_key = ?", manualGateway, manualMeter);

            jdbc.execute(seedSql());

            assertThat(childrenOf(manualGateway)).containsExactly(manualMeter);
            List<String> expectedFirst = new java.util.ArrayList<>(meters.subList(0, 8));
            expectedFirst.remove(manualMeter);
            assertThat(childrenOf("demo-gw-01")).containsExactlyElementsOf(expectedFirst);
            assertThat(childrenOf("demo-gw-02")).containsExactlyElementsOf(meters.subList(8, 16));
        } finally {
            // 恢复种子状态：删人工网关与重放出的网关，再重放一次
            jdbc.update("delete from device where device_key in (?, 'demo-gw-01', 'demo-gw-02')", manualGateway);
            jdbc.execute(seedSql());
        }
        assertThat(childrenOf("demo-gw-01")).containsExactlyElementsOf(meters.subList(0, 8));
    }

    /** 「三相电表（华东）」未退役设备的 Key，按 Key 排序。 */
    private List<String> meterKeys() {
        return jdbc.queryForList("""
                select d.device_key from device d join product p on p.id = d.product_id
                join tenant t on t.id = d.tenant_id
                where t.code = 'huadong-power' and p.product_key = '9jgfofkz0juzitzu' and d.status <> 'RETIRED'
                order by d.device_key
                """, String.class);
    }

    /** 绑在指定网关下的子设备 Key，按 Key 排序。 */
    private List<String> childrenOf(String gatewayKey) {
        return jdbc.queryForList("""
                select c.device_key from device c join device g on g.id = c.gateway_device_id
                where g.device_key = ? order by c.device_key
                """, String.class, gatewayKey);
    }

    private static String seedSql() throws IOException {
        return StreamUtils.copyToString(new ClassPathResource("db/migration/V25__gateway_demo.sql").getInputStream(),
                StandardCharsets.UTF_8);
    }
}
