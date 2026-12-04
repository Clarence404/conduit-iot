package dev.conduit.server.credential;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * V17 演示数据（V0.4-B spec 8）：4 个演示租户各有 1 台已退役演示设备与一条 CANCELLED(RETIRED) 轮换；
 * 西北新能源有已完成的批量轮换示例任务（4 成功 1 设备拒绝）与对应的轮换记录；重复执行种子不重复插入；
 * 演示导入文件 deploy/demo/import-demo.csv 预览恰好报告一行错误。
 */
class ProvisioningDemoSeedIT extends IntegrationTestBase {

    /** V4 种子产品的 Key（与 V17 识别演示产品的方式一致）。 */
    private static final String DEMO_PRODUCT_KEYS = "'dejtincij1l0yqa4','w2fd1snbpqtlbzhr','9jgfofkz0juzitzu',"
            + "'z60fbocjqk1cffaf','qd68hs6nyyvjzdlp','krt4olr7kdxcmn3i','a84uiv3uvcdrlci5','yl6159y2bl3xnt5y'";
    private static final String JOB_NAME = "逆变器季度轮换密钥";
    private static final List<String> DEMO_TENANTS = List.of("default", "huadong-power", "huanan-water", "xibei-energy");

    @Test
    void everyDemoTenantHasOneRetiredDeviceWithCancelledRotation() {
        for (String code : DEMO_TENANTS) {
            String key = "demo-retired-" + code;
            Map<String, Object> device = jdbc.queryForMap("""
                    select d.* from device d join tenant t on t.id = d.tenant_id
                    where t.code = ? and d.device_key = ?
                    """, code, key);
            assertThat(device.get("status")).isEqualTo("RETIRED");
            assertThat(device.get("name")).isEqualTo("已退役演示设备");
            assertThat(device.get("retired_by_name")).isEqualTo("演示数据");
            assertThat(device.get("retired_at")).isNotNull();
            assertThat(device.get("secret_hash")).isEqualTo("0".repeat(64));
            assertThat(device.get("secret_salt")).isEqualTo("0".repeat(32));
            assertThat(jdbc.queryForObject("select s.is_default from site s where s.id = ?", Boolean.class,
                    device.get("site_id"))).isTrue();
            long minProduct = jdbc.queryForObject("select min(id) from product where tenant_id = ? and product_key in ("
                    + DEMO_PRODUCT_KEYS + ")", Long.class, device.get("tenant_id"));
            assertThat(((Number) device.get("product_id")).longValue()).isEqualTo(minProduct);

            List<Map<String, Object>> rotations = jdbc.queryForList(
                    "select state, reason from device_credential_rotation where device_id = ?", device.get("id"));
            assertThat(rotations).hasSize(1);
            assertThat(rotations.get(0).get("state")).isEqualTo("CANCELLED");
            assertThat(rotations.get(0).get("reason")).isEqualTo("RETIRED");
        }
        assertThat(jdbc.queryForObject("select count(*) from device where device_key like 'demo-retired-%'",
                Integer.class)).isEqualTo(4);
    }

    @Test
    void northwestTenantHasCompletedRotationJobWithFourSuccessAndOneRejected() {
        Map<String, Object> job = jdbc.queryForMap("""
                select j.* from batch_job j join tenant t on t.id = j.tenant_id
                where t.code = 'xibei-energy' and j.name = ?
                """, JOB_NAME);
        long id = ((Number) job.get("id")).longValue();
        assertThat(job.get("type")).isEqualTo("ROTATE_SECRET");
        assertThat(job.get("state")).isEqualTo("COMPLETED");
        assertThat(job.get("total")).isEqualTo(5);
        assertThat(job.get("succeeded_count")).isEqualTo(4);
        assertThat(job.get("failed_count")).isEqualTo(1);
        assertThat(job.get("pending_count")).isEqualTo(0);
        assertThat(job.get("running_count")).isEqualTo(0);
        assertThat(jdbc.queryForObject(
                "select tracking_until < now() and finished_at is not null from batch_job where id = ?",
                Boolean.class, id)).isTrue();

        List<Map<String, Object>> items = jdbc.queryForList(
                "select device_key, seq, state, reason, ref_id from batch_job_item where job_id = ? order by seq", id);
        List<String> firstFive = jdbc.queryForList("""
                select d.device_key from device d join product p on p.id = d.product_id join tenant t on t.id = d.tenant_id
                where t.code = 'xibei-energy' and p.name = '光伏逆变器' and d.status <> 'RETIRED'
                order by d.device_key limit 5
                """, String.class);
        assertThat(items).extracting(r -> r.get("device_key")).containsExactlyElementsOf(firstFive);
        assertThat(items).extracting(r -> r.get("state")).filteredOn("SUCCEEDED"::equals).hasSize(4);
        assertThat(items.get(0).get("state")).isEqualTo("FAILED");
        assertThat(items.get(0).get("reason")).isEqualTo("REJECTED");

        List<Map<String, Object>> rotations = jdbc.queryForList("""
                select id, state, device_code from device_credential_rotation where batch_job_id = ? order by id
                """, id);
        assertThat(rotations).hasSize(5);
        assertThat(rotations).filteredOn(r -> "COMPLETED".equals(r.get("state"))).hasSize(4);
        assertThat(rotations).filteredOn(r -> "REJECTED".equals(r.get("state")))
                .singleElement().satisfies(r -> assertThat(r.get("device_code")).isEqualTo(1));
        // 每条设备记录都指向自己的轮换
        assertThat(items).extracting(r -> r.get("ref_id"))
                .containsExactlyInAnyOrderElementsOf(rotations.stream().map(r -> r.get("id")).toList());
    }

    @Test
    void reRunningTheSeedChangesNothing() throws Exception {
        Integer devices = jdbc.queryForObject("select count(*) from device", Integer.class);
        Integer jobs = jdbc.queryForObject("select count(*) from batch_job", Integer.class);
        Integer items = jdbc.queryForObject("select count(*) from batch_job_item", Integer.class);
        Integer rotations = jdbc.queryForObject("select count(*) from device_credential_rotation", Integer.class);
        String sql = StreamUtils.copyToString(
                new ClassPathResource("db/migration/V17__provisioning_demo_seed.sql").getInputStream(),
                StandardCharsets.UTF_8);

        jdbc.execute(sql);

        assertThat(jdbc.queryForObject("select count(*) from device", Integer.class)).isEqualTo(devices);
        assertThat(jdbc.queryForObject("select count(*) from batch_job", Integer.class)).isEqualTo(jobs);
        assertThat(jdbc.queryForObject("select count(*) from batch_job_item", Integer.class)).isEqualTo(items);
        assertThat(jdbc.queryForObject("select count(*) from device_credential_rotation", Integer.class))
                .isEqualTo(rotations);
    }

    @Test
    void importDemoCsvPreviewsExactlyOneError() throws Exception {
        // 测试工作目录是模块目录，演示文件在仓库根的 deploy/demo
        byte[] csv = Files.readAllBytes(Path.of("..", "deploy", "demo", "import-demo.csv"));
        long tenant = jdbc.queryForObject("select id from tenant where code = 'xibei-energy'", Long.class);
        String token = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        String productKey = jdbc.queryForObject(
                "select p.product_key from product p where p.tenant_id = ? and p.name = '光伏逆变器'",
                String.class, tenant);

        String body = mvc.perform(multipart("/api/v1/device-imports")
                        .file(new MockMultipartFile("file", "import-demo.csv", "text/csv", csv))
                        .param("productKey", productKey).param("dryRun", "true")
                        .header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat((Integer) JsonPath.read(body, "$.total")).isEqualTo(10);
        assertThat((Integer) JsonPath.read(body, "$.valid")).isEqualTo(9);
        List<Integer> rows = JsonPath.read(body, "$.errors[*].row");
        List<String> columns = JsonPath.read(body, "$.errors[*].column");
        assertThat(rows).containsExactly(8);
        assertThat(columns).containsExactly("assetCode");
    }

    @Test
    void retiredDeviceNeverAttachesToManuallyCreatedProducts() throws Exception {
        String sql = StreamUtils.copyToString(
                new ClassPathResource("db/migration/V17__provisioning_demo_seed.sql").getInputStream(),
                StandardCharsets.UTF_8);
        // 迁移文件中第 1 节（每个租户 1 台已退役演示设备）的那条语句
        String retiredStatement = sql.substring(sql.indexOf("-- 1."), sql.indexOf("-- 2."));
        String key = "demo-retired-default";
        long tenant = defaultTenantId();
        long manualId = -1_000_000L - (System.nanoTime() % 1000);
        try {
            // 删掉已种下的退役设备（轮换记录随设备级联删除），再放一个 id 比所有演示产品都小的人工产品，重放该语句
            jdbc.update("delete from device where device_key = ?", key);
            jdbc.update("insert into product (id, tenant_id, product_key, name) values (?, ?, ?, '人工建的产品')",
                    manualId, tenant, unique("manual"));

            jdbc.execute(retiredStatement);

            assertThat(jdbc.queryForObject("select count(*) from device where device_key = ?", Integer.class, key))
                    .isEqualTo(1);
            assertThat(jdbc.queryForObject("""
                    select p.product_key in (%s) from device d join product p on p.id = d.product_id
                    where d.device_key = ?
                    """.formatted(DEMO_PRODUCT_KEYS), Boolean.class, key)).isTrue();
        } finally {
            // 清理：删人工产品与重放出的设备，再重放一次恢复种子状态
            jdbc.update("delete from device where device_key = ?", key);
            jdbc.update("delete from product where id = ?", manualId);
            jdbc.execute(retiredStatement);
        }
        for (String code : DEMO_TENANTS) {
            assertThat(jdbc.queryForObject("""
                    select p.product_key in (%s) from device d join product p on p.id = d.product_id
                    where d.device_key = ?
                    """.formatted(DEMO_PRODUCT_KEYS), Boolean.class, "demo-retired-" + code)).isTrue();
        }
    }
}
