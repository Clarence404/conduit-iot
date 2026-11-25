package dev.conduit.server.thingmodel;

import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 校验 V12 演示服务定义：每个演示产品恰好得到约定的服务，且重复执行同一段插入不产生变化。 */
class CommandDemoSeedIT extends IntegrationTestBase {

    private List<String> services(String tenantCode, String productName) {
        return jdbc.queryForList("""
                select s.identifier from product_service s
                join tenant t on t.id = s.tenant_id
                join product p on p.id = s.product_id
                where t.code = ? and p.name = ? order by s.identifier
                """, String.class, tenantCode, productName);
    }

    @Test
    void demoProductsGetTheListedServices() {
        assertThat(services("huanan-water", "智能水表")).containsExactly("selfTest", "setValve");
        assertThat(services("xibei-energy", "光伏逆变器")).containsExactly("diagnose", "setPowerLimit");
        assertThat(services("default", "三相电表（演示）")).containsExactly("selfTest");
        assertThat(services("huadong-power", "三相电表（华东）")).containsExactly("selfTest");
    }

    @Test
    void reRunningTheSeedChangesNothing() throws Exception {
        Integer before = jdbc.queryForObject("select count(*) from product_service", Integer.class);
        String sql = StreamUtils.copyToString(
                new ClassPathResource("db/migration/V12__command_demo_seed.sql").getInputStream(),
                StandardCharsets.UTF_8);

        jdbc.execute(sql);

        assertThat(jdbc.queryForObject("select count(*) from product_service", Integer.class)).isEqualTo(before);
    }
}
