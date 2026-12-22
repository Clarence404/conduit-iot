package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** 报表生成 / 下载 IT 共用的造数与驱动工具（直接写库，不经接口）。 */
final class ReportTestSupport {

    private ReportTestSupport() {
    }

    /** 可前进的时钟，起点比数据库 now() 稍晚（毫秒精度），刚插入的运行立即到期。 */
    static final class MutableClock extends Clock {
        private volatile Instant now = Instant.now().plusSeconds(5).truncatedTo(ChronoUnit.MILLIS);

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /**
     * 插入一条启用的日报计划（上海时区，下次运行在一天后）。
     *
     * @param params 参数 JSON 文本
     */
    static long schedule(JdbcTemplate jdbc, long tenant, String name, ReportType type, String params, Long projectId,
                         Long siteId, Long ownerUserId, boolean impersonated) {
        return jdbc.queryForObject("""
                insert into report_schedule (tenant_id, scope_project_id, scope_site_id, name, type, params, frequency,
                    send_time, timezone, enabled, next_run_at, owner_user_id, owner_impersonated, owner_name,
                    created_by_name, updated_by_name)
                values (?, ?, ?, ?, ?, cast(? as jsonb), 'DAILY', '08:00', 'Asia/Shanghai', true, now() + interval '1 day',
                    ?, ?, 'owner', 'seed', 'seed') returning id
                """, Long.class, tenant, projectId, siteId, name, type.name(), params, ownerUserId, impersonated);
    }

    /**
     * 插入一条待生成的运行（PENDING）。
     *
     * @param def           定义快照
     * @param nextAttemptAt 到期时刻
     * @param attempts      已失败次数
     */
    static long run(JdbcTemplate jdbc, ObjectMapper json, long tenant, long schedule, ReportDefinition def,
                    Instant start, Instant end, String label, Instant nextAttemptAt, int attempts) {
        return jdbc.queryForObject("""
                insert into report_run (tenant_id, schedule_id, trigger, period_start, period_end, period_label,
                    definition, state, attempts, next_attempt_at)
                values (?, ?, 'SCHEDULED', ?, ?, ?, cast(? as jsonb), 'PENDING', ?, ?) returning id
                """, Long.class, tenant, schedule, Timestamp.from(start), Timestamp.from(end), label,
                def.toJson(json).toString(), attempts, Timestamp.from(nextAttemptAt));
    }

    /** 定义快照。 */
    static ReportDefinition definition(String name, ReportType type, JsonNode params, ScopeSnapshot scope,
                                       String timezone, ReportFrequency frequency) {
        return new ReportDefinition(name, type, params, scope, timezone, frequency);
    }

    /** 运行行（不含内容）。 */
    static Map<String, Object> runRow(JdbcTemplate jdbc, long id) {
        return jdbc.queryForMap("select id, state, reason, attempts, next_attempt_at, last_error, row_count, size_bytes, "
                + "summary, generated_at, content is null as no_content from report_run where id = ?", id);
    }

    /** 运行的未压缩内容（UTF-8 文本，含 BOM）；没有内容为 null。 */
    static String content(JdbcTemplate jdbc, long id) throws Exception {
        byte[] gz = jdbc.queryForObject("select content from report_run where id = ?", byte[].class, id);
        if (gz == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ReportContent.inflateTo(gz, out);
        return out.toString(StandardCharsets.UTF_8);
    }

    /** 去掉 BOM 后按 CRLF 拆行。 */
    static List<String> lines(String content) {
        String body = content.startsWith("\uFEFF") ? content.substring(1) : content;
        return List.of(body.split("\r\n"));
    }

    /**
     * 反复执行生成轮，直到该运行满足条件（库里也可能有其他测试留下的运行）；最多 30 轮。
     *
     * @return 最终的运行行
     */
    static Map<String, Object> runUntil(ReportGenerationWorker worker, JdbcTemplate jdbc, long id,
                                        Predicate<Map<String, Object>> done) {
        Map<String, Object> row = runRow(jdbc, id);
        for (int i = 0; i < 30 && !done.test(row); i++) {
            worker.runOnce();
            row = runRow(jdbc, id);
        }
        return row;
    }

    /** 运行已离开 PENDING / GENERATING。 */
    static Predicate<Map<String, Object>> finished() {
        return row -> !"PENDING".equals(row.get("state")) && !"GENERATING".equals(row.get("state"));
    }

    static Instant instant(Object ts) {
        return ((Timestamp) ts).toInstant();
    }
}
