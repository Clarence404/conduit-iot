package dev.conduit.server.ota;

import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V19 演示数据（V0.4-C spec 8）：演示租户的智能水表、光伏逆变器各有 1.0.0 / 1.1.0 两个确定性内容的固件包，
 * {@code sha256} 等于块内容的哈希；西北新能源有已完成的批量升级示例任务（4 成功 1 设备报告失败）与对应升级记录；
 * 重复执行种子不重复插入。
 */
class OtaDemoSeedIT extends IntegrationTestBase {

    private static final String JOB_NAME = "逆变器固件升级 1.1.0";
    /** 各演示租户中有固件包的演示产品（按 V4 名称）。 */
    private static final Map<String, List<String>> PRODUCTS_BY_TENANT = Map.of(
            "default", List.of(),
            "huadong-power", List.of(),
            "huanan-water", List.of("智能水表"),
            "xibei-energy", List.of("光伏逆变器"));

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Test
    void demoProductsHaveTwoDeterministicPackagesWithMatchingSha() throws Exception {
        for (Map.Entry<String, List<String>> tenant : PRODUCTS_BY_TENANT.entrySet()) {
            List<Map<String, Object>> packages = jdbc.queryForList("""
                    select pk.id, pk.version, pk.size_bytes, pk.sha256, pk.created_by_name, p.name, p.product_key
                    from ota_package pk join product p on p.id = pk.product_id join tenant t on t.id = pk.tenant_id
                    where t.code = ? and pk.created_by_name = '演示数据'
                    order by p.name, pk.version
                    """, tenant.getKey());
            assertThat(packages).as("demo packages of %s", tenant.getKey()).hasSize(tenant.getValue().size() * 2);
            for (Map<String, Object> pkg : packages) {
                assertThat(tenant.getValue()).contains((String) pkg.get("name"));
                long id = ((Number) pkg.get("id")).longValue();
                List<byte[]> chunks = jdbc.queryForList(
                        "select data from ota_package_chunk where package_id = ? order by seq", byte[].class, id);
                assertThat(chunks).as("chunks of package %d", id).hasSize(1);
                byte[] data = chunks.get(0);
                assertThat(data).hasSize(262_144);
                assertThat(((Number) pkg.get("size_bytes")).longValue()).isEqualTo(262_144L);
                assertThat(pkg.get("sha256")).isEqualTo(sha256(data));
                String line = "conduit-demo-firmware-" + pkg.get("product_key") + "-" + pkg.get("version") + "\n";
                assertThat(new String(data, 0, line.length(), StandardCharsets.UTF_8)).isEqualTo(line);
            }
            if (!packages.isEmpty()) {
                assertThat(packages).extracting(p -> p.get("version")).containsExactly("1.0.0", "1.1.0");
                assertThat(packages.get(0).get("sha256")).isNotEqualTo(packages.get(1).get("sha256"));
            }
        }
    }

    @Test
    void northwestTenantHasCompletedUpgradeJobWithFourSuccessAndOneFailure() {
        Map<String, Object> job = jdbc.queryForMap("""
                select j.* from batch_job j join tenant t on t.id = j.tenant_id
                where t.code = 'xibei-energy' and j.name = ?
                """, JOB_NAME);
        long id = ((Number) job.get("id")).longValue();
        assertThat(job.get("type")).isEqualTo("UPGRADE_FIRMWARE");
        assertThat(job.get("state")).isEqualTo("COMPLETED");
        assertThat(job.get("total")).isEqualTo(5);
        assertThat(job.get("succeeded_count")).isEqualTo(4);
        assertThat(job.get("failed_count")).isEqualTo(1);
        assertThat(job.get("pending_count")).isEqualTo(0);
        assertThat(job.get("running_count")).isEqualTo(0);
        assertThat(jdbc.queryForObject(
                "select tracking_until < now() and finished_at is not null from batch_job where id = ?",
                Boolean.class, id)).isTrue();
        Long packageId = jdbc.queryForObject("select (payload ->> 'packageId')::bigint from batch_job where id = ?",
                Long.class, id);
        assertThat(jdbc.queryForObject("""
                select pk.version from ota_package pk join product p on p.id = pk.product_id
                where pk.id = ? and p.name = '光伏逆变器'
                """, String.class, packageId)).isEqualTo("1.1.0");

        List<Map<String, Object>> items = jdbc.queryForList(
                "select device_key, seq, state, reason, detail, ref_id from batch_job_item where job_id = ? order by seq",
                id);
        List<String> firstFive = jdbc.queryForList("""
                select d.device_key from device d join product p on p.id = d.product_id join tenant t on t.id = d.tenant_id
                where t.code = 'xibei-energy' and p.name = '光伏逆变器' and d.status <> 'RETIRED'
                order by d.device_key limit 5
                """, String.class);
        assertThat(items).extracting(r -> r.get("device_key")).containsExactlyElementsOf(firstFive);
        assertThat(items).extracting(r -> r.get("state")).filteredOn("SUCCEEDED"::equals).hasSize(4);
        // 第 2 台与模拟器里安装恒失败的那台一致
        assertThat(items.get(1).get("state")).isEqualTo("FAILED");
        assertThat(items.get(1).get("reason")).isEqualTo("DEVICE_FAILED");
        assertThat(items.get(1).get("detail")).isEqualTo("code=3: 存储空间不足");

        List<Map<String, Object>> upgrades = jdbc.queryForList("""
                select id, state, device_code, device_message, package_id, target_version, token_hash
                from device_ota_upgrade where batch_job_id = ? order by id
                """, id);
        assertThat(upgrades).hasSize(5);
        assertThat(upgrades).filteredOn(r -> "SUCCEEDED".equals(r.get("state"))).hasSize(4);
        assertThat(upgrades).filteredOn(r -> "FAILED".equals(r.get("state"))).singleElement().satisfies(r -> {
            assertThat(r.get("device_code")).isEqualTo(3);
            assertThat(r.get("device_message")).isEqualTo("存储空间不足");
        });
        assertThat(upgrades).allSatisfy(r -> {
            assertThat(((Number) r.get("package_id")).longValue()).isEqualTo(packageId);
            assertThat(r.get("target_version")).isEqualTo("1.1.0");
            assertThat((String) r.get("token_hash")).matches("[0-9a-f]{64}");
        });
        assertThat(upgrades).extracting(r -> r.get("token_hash")).doesNotHaveDuplicates();
        assertThat(items).extracting(r -> r.get("ref_id"))
                .containsExactlyInAnyOrderElementsOf(upgrades.stream().map(r -> r.get("id")).toList());
        // 演示任务已结束：没有进行中的升级
        assertThat(jdbc.queryForObject("""
                select count(*) from device_ota_upgrade where batch_job_id = ? and state in ('NOTIFIED', 'IN_PROGRESS')
                """, Integer.class, id)).isZero();
    }

    @Test
    void reRunningTheSeedChangesNothing() throws Exception {
        String[] tables = {"ota_package", "ota_package_chunk", "batch_job", "batch_job_item", "device_ota_upgrade"};
        Map<String, Integer> before = new java.util.HashMap<>();
        for (String table : tables) {
            before.put(table, jdbc.queryForObject("select count(*) from " + table, Integer.class));
        }
        String sql = StreamUtils.copyToString(
                new ClassPathResource("db/migration/V19__ota_demo_seed.sql").getInputStream(), StandardCharsets.UTF_8);

        jdbc.execute(sql);

        for (String table : tables) {
            assertThat(jdbc.queryForObject("select count(*) from " + table, Integer.class)).as(table)
                    .isEqualTo(before.get(table));
        }
    }
}
