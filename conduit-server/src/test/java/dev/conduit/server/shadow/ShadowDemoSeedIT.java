package dev.conduit.server.shadow;

import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 校验 V14 演示数据：可写属性、预置的 6 台影子（每个产品设备 Key 最后 2 台），重复执行同一迁移脚本不产生变化。 */
class ShadowDemoSeedIT extends IntegrationTestBase {

    private boolean writable(String tenantCode, String productName, String identifier) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select pp.writable from product_property pp
                join tenant t on t.id = pp.tenant_id
                join product p on p.id = pp.product_id
                where t.code = ? and p.name = ? and pp.identifier = ?
                """, Boolean.class, tenantCode, productName, identifier));
    }

    private List<String> shadowedKeys(String tenantCode, String productName) {
        return jdbc.queryForList("""
                select d.device_key from device_shadow s
                join device d on d.id = s.device_id
                join product p on p.id = d.product_id
                join tenant t on t.id = s.tenant_id
                where t.code = ? and p.name = ? order by d.device_key desc
                """, String.class, tenantCode, productName);
    }

    private List<String> lastTwoKeys(String tenantCode, String productName) {
        return jdbc.queryForList("""
                select d.device_key from device d
                join product p on p.id = d.product_id
                join tenant t on t.id = d.tenant_id
                where t.code = ? and p.name = ? order by d.device_key desc limit 2
                """, String.class, tenantCode, productName);
    }

    @Test
    void demoProductsHaveWritablePropertiesAndSixShadows() {
        assertThat(writable("huanan-water", "智能水表", "valve")).isTrue();
        assertThat(writable("xibei-energy", "光伏逆变器", "powerLimit")).isTrue();
        assertThat(writable("huadong-power", "变压器温控器", "alarmThreshold")).isTrue();
        assertThat(writable("huanan-water", "智能水表", "flow")).isFalse();

        assertThat(jdbc.queryForObject("""
                select count(*) from product_property pp join product p on p.id = pp.product_id
                where p.name = '光伏逆变器' and pp.identifier = 'powerLimit'
                  and pp.data_type = 'INT' and pp.min_value = 0 and pp.max_value = 100 and pp.unit = '%'
                """, Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                select count(*) from product_property pp join product p on p.id = pp.product_id
                where p.name = '变压器温控器' and pp.identifier = 'alarmThreshold'
                  and pp.data_type = 'DOUBLE' and pp.decimals = 1 and pp.min_value = 60 and pp.max_value = 120
                """, Integer.class)).isEqualTo(1);

        for (String[] product : new String[][]{{"huanan-water", "智能水表"}, {"xibei-energy", "光伏逆变器"},
                {"huadong-power", "变压器温控器"}}) {
            assertThat(shadowedKeys(product[0], product[1])).hasSize(2)
                    .containsExactlyElementsOf(lastTwoKeys(product[0], product[1]));
        }
        assertThat(jdbc.queryForObject("""
                select count(*) from (select s.* from device_shadow s join device d on d.id = s.device_id
                  join product p on p.id = d.product_id
                  where p.name in ('智能水表', '光伏逆变器', '变压器温控器')
                    and s.tenant_id in (select id from tenant where code in ('huanan-water', 'xibei-energy', 'huadong-power'))) ds
                where version = 1 and acked_version = 0 and rejected_version is null and last_sent_at is null
                  and (select count(*) from jsonb_object_keys(desired)) = 1
                """, Integer.class)).isEqualTo(6);
        // 期望值落在属性范围内
        assertThat(jdbc.queryForObject("""
                select count(*) from (select s.* from device_shadow s join device d on d.id = s.device_id
                  join product p on p.id = d.product_id
                  where p.name in ('智能水表', '光伏逆变器', '变压器温控器')
                    and s.tenant_id in (select id from tenant where code in ('huanan-water', 'xibei-energy', 'huadong-power'))) ds
                where (desired -> 'powerLimit' ->> 'value')::numeric not between 0 and 100
                   or (desired -> 'alarmThreshold' ->> 'value')::numeric not between 60 and 120
                """, Integer.class)).isZero();
    }

    @Test
    void reRunningTheSeedChangesNothing() throws Exception {
        Integer shadows = jdbc.queryForObject("select count(*) from device_shadow", Integer.class);
        Integer props = jdbc.queryForObject("select count(*) from product_property", Integer.class);
        // 人工改过的影子不被覆盖
        Long manual = jdbc.queryForObject("select s.device_id from device_shadow s join device d on d.id = s.device_id "
                + "join product p on p.id = d.product_id where p.name = '智能水表' "
                + "and s.tenant_id = (select id from tenant where code = 'huanan-water') "
                + "order by d.device_key desc limit 1", Long.class);
        jdbc.update("update device_shadow set version = 77, acked_version = 77 where device_id = ?", manual);
        String sql = StreamUtils.copyToString(
                new ClassPathResource("db/migration/V14__device_shadow.sql").getInputStream(),
                StandardCharsets.UTF_8);
        // 只重放演示数据部分（建表 / 加列不可重复执行）
        String seed = sql.substring(sql.indexOf("-- 演示数据"));

        jdbc.execute(seed);

        assertThat(jdbc.queryForObject("select count(*) from device_shadow", Integer.class)).isEqualTo(shadows);
        assertThat(jdbc.queryForObject("select count(*) from product_property", Integer.class)).isEqualTo(props);
        assertThat(jdbc.queryForObject("select version from device_shadow where device_id = ?", Long.class, manual))
                .isEqualTo(77);
        jdbc.update("update device_shadow set version = 1, acked_version = 0 where device_id = ?", manual);
    }
}
