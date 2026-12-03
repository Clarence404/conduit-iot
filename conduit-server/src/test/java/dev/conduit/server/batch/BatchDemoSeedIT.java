package dev.conduit.server.batch;

import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V15 演示数据（spec 10）：演示租户「西北新能源」有一个已完成的示例任务「光伏逆变器限值 80 %」，
 * 10 台光伏逆变器（按设备 Key 排序的前 10 台），9 台成功、最后 1 台结果未知（NOT_ACKED）；已过结果跟踪期；
 * 只在该演示租户；重复执行种子不重复插入。
 */
class BatchDemoSeedIT extends IntegrationTestBase {

    private static final String NAME = "光伏逆变器限值 80 %";

    private Map<String, Object> demoJob() {
        return jdbc.queryForMap("""
                select j.* from batch_job j join tenant t on t.id = j.tenant_id
                where t.code = 'xibei-energy' and j.name = ?
                """, NAME);
    }

    @Test
    void demoTenantHasCompletedExampleJob() {
        Map<String, Object> job = demoJob();
        long id = ((Number) job.get("id")).longValue();
        assertThat(job.get("state")).isEqualTo("COMPLETED");
        assertThat(job.get("type")).isEqualTo("SET_DESIRED");
        assertThat(job.get("total")).isEqualTo(10);
        assertThat(job.get("succeeded_count")).isEqualTo(9);
        assertThat(job.get("unknown_count")).isEqualTo(1);
        assertThat(job.get("pending_count")).isEqualTo(0);
        assertThat(job.get("running_count")).isEqualTo(0);
        assertThat(job.get("scope_project_id")).isNull();
        assertThat(jdbc.queryForObject("select payload ->> 'desired' from batch_job where id = ?", String.class, id))
                .isEqualTo("{\"powerLimit\": 80}");
        // 已过结果跟踪期，执行器不会再认领
        assertThat(jdbc.queryForObject("select tracking_until < now() and finished_at is not null from batch_job where id = ?",
                Boolean.class, id)).isTrue();

        List<Map<String, Object>> items = jdbc.queryForList(
                "select device_key, seq, state, reason from batch_job_item where job_id = ? order by seq", id);
        List<String> firstTen = jdbc.queryForList("""
                select d.device_key from device d join product p on p.id = d.product_id join tenant t on t.id = d.tenant_id
                where t.code = 'xibei-energy' and p.name = '光伏逆变器' order by d.device_key limit 10
                """, String.class);
        assertThat(items).extracting(r -> r.get("device_key")).containsExactlyElementsOf(firstTen);
        assertThat(items).extracting(r -> r.get("state")).filteredOn("SUCCEEDED"::equals).hasSize(9);
        assertThat(items.get(9).get("state")).isEqualTo("UNKNOWN");
        assertThat(items.get(9).get("reason")).isEqualTo("NOT_ACKED");

        assertThat(jdbc.queryForObject("select count(*) from batch_job where name = ?", Integer.class, NAME)).isEqualTo(1);
    }

    @Test
    void reRunningTheSeedChangesNothing() throws Exception {
        Integer jobs = jdbc.queryForObject("select count(*) from batch_job", Integer.class);
        Integer items = jdbc.queryForObject("select count(*) from batch_job_item", Integer.class);
        String sql = StreamUtils.copyToString(new ClassPathResource("db/migration/V15__batch_jobs.sql").getInputStream(),
                StandardCharsets.UTF_8);
        // 只重放演示数据部分（建表 / 加列不可重复执行）
        jdbc.execute(sql.substring(sql.indexOf("-- 演示数据（spec 10）")));
        assertThat(jdbc.queryForObject("select count(*) from batch_job", Integer.class)).isEqualTo(jobs);
        assertThat(jdbc.queryForObject("select count(*) from batch_job_item", Integer.class)).isEqualTo(items);
    }
}
