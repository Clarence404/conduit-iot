package dev.conduit.server.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.export.ExportSupport;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 报表运行文件下载 {@code GET /api/v1/report-runs/{id}/file}（V0.6-C spec 8、9.2，enforce 授权模式）：响应头与文件名、
 * 服务端解压且正文以 BOM 开头；下载要求计划范围上的 report.read 加运行快照范围上类型的数据权限（只有 report.read 的自定义角色
 * 404；计划改窄后窄范围用户不能下载旧运行；视图 canDownload 同步）；发送失败但有内容的可下载；没有内容 409
 * {@code REPORT_FILE_UNAVAILABLE}。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class ReportDownloadIT extends IntegrationTestBase {

    private static final Instant START = Instant.parse("2026-12-14T16:00:00Z");
    private static final Instant END = Instant.parse("2026-12-15T16:00:00Z");

    @Autowired
    ObjectMapper json;

    private long tenant;
    private String admin;
    private long schedule;
    private static final String NAME = "告警:日报 A";

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("rd-");
        String adminName = createUser(tenant, Roles.TENANT_ADMIN, false);
        admin = bearer(login(adminName, TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        schedule = ReportTestSupport.schedule(jdbc, tenant, NAME, ReportType.ALARM_SUMMARY, "{}", null, null,
                userId(adminName), false);
    }

    /** 插入一条运行；content 非空时为 READY 并存入 gzip 内容。 */
    private long run(String state, String reason, String csvBody, int dayOffset) throws Exception {
        ReportDefinition def = new ReportDefinition(NAME, ReportType.ALARM_SUMMARY, json.readTree("{}"),
                ScopeSnapshot.tenant(), "Asia/Shanghai", ReportFrequency.DAILY);
        long id = ReportTestSupport.run(jdbc, json, tenant, schedule, def, START.plusSeconds(86400L * dayOffset),
                END.plusSeconds(86400L * dayOffset), "2026-12-15", Instant.now(), 0);
        jdbc.update("update report_run set state = ?, reason = ? where id = ?", state, reason, id);
        if (csvBody != null) {
            ReportContent content = new ReportContent(1 << 20);
            ExportSupport.writeTo(content.writer(), csv -> {
                csv.row(List.of("告警ID", "级别"));
                csv.row(List.of("1", csvBody));
                return 1;
            });
            jdbc.update("update report_run set content = ?, size_bytes = ?, row_count = 1, generated_at = now() "
                    + "where id = ?", content.gzipped(), content.uncompressedBytes(), id);
        }
        return id;
    }

    private MockHttpServletResponse download(String token, long run) throws Exception {
        return mvc.perform(get("/api/v1/report-runs/{id}/file", run).header(HttpHeaders.AUTHORIZATION, token))
                .andReturn().getResponse();
    }

    private String member(String roleKey, String permissions) throws Exception {
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleKey\":\"%s\",\"name\":\"下载 %s\",\"scopeMask\":\"TENANT\",\"permissions\":%s}"
                        .formatted(roleKey, roleKey, permissions))).andExpect(status().is2xxSuccessful());
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"%s\",\"scopeType\":\"TENANT\"}]".formatted(roleKey)))
                .andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    /** 响应头同 V0.6-B 导出；文件名为「名称-周期标签.csv」（名称中的冒号换成 _）；正文解压后以 BOM 开头。 */
    @Test
    void downloadInflatesWithBom() throws Exception {
        long r = run("READY", null, "紧急", 0);

        MockHttpServletResponse res = download(admin, r);

        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getContentType()).isEqualTo("text/csv;charset=UTF-8");
        assertThat(res.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(res.getHeader(HttpHeaders.CONTENT_DISPOSITION))
                .isEqualTo(ReportFiles.contentDisposition("告警_日报 A-2026-12-15.csv"))
                .startsWith("attachment; filename*=UTF-8''%E5%91%8A%E8%AD%A6_%E6%97%A5%E6%8A%A5%20A-2026-12-15.csv");
        byte[] body = res.getContentAsByteArray();
        assertThat(body[0]).isEqualTo((byte) 0xEF);
        assertThat(body[1]).isEqualTo((byte) 0xBB);
        assertThat(body[2]).isEqualTo((byte) 0xBF);
        assertThat(new String(body, StandardCharsets.UTF_8)).isEqualTo("\uFEFF告警ID,级别\r\n1,紧急\r\n");
    }

    /** 只有 report.read 的自定义角色下载 404（视图 canDownload 为 false）；加上 alarm.read 后 200（canDownload 为 true）。 */
    @Test
    void downloadRequiresDataPermission() throws Exception {
        long r = run("READY", null, "紧急", 0);
        String readOnly = member("CUSTOM_RPT_READ_ONLY", "[\"report.read\"]");
        String withData = member("CUSTOM_RPT_READ_ALARM", "[\"report.read\",\"alarm.read\"]");

        assertThat(download(readOnly, r).getStatus()).isEqualTo(404);
        mvc.perform(get("/api/v1/report-schedules/{id}/runs", schedule).header(HttpHeaders.AUTHORIZATION, readOnly))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].canDownload").value(false));

        assertThat(download(withData, r).getStatus()).isEqualTo(200);
        mvc.perform(get("/api/v1/report-schedules/{id}/runs", schedule).header(HttpHeaders.AUTHORIZATION, withData))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].canDownload").value(true));

        // 不存在的运行与其他租户的运行同样 404
        assertThat(download(withData, r + 1_000_000).getStatus()).isEqualTo(404);
    }

    /**
     * 库中内容在中途损坏（截断的 gzip）：已写出部分字节后不返回 200 加截断的文件，而是与导出中途失败一样抛出中断异常、
     * 由容器断开连接（MockMvc 中表现为请求抛出异常）。
     */
    @Test
    void corruptContentMidStreamAbortsConnection() throws Exception {
        long r = run("READY", null, "紧急", 0);
        java.util.Random random = new java.util.Random(7);
        StringBuilder big = new StringBuilder();
        while (big.length() < 400_000) {
            big.append(Long.toHexString(random.nextLong()));
        }
        ReportContent content = new ReportContent(1 << 24);
        ExportSupport.writeTo(content.writer(), csv -> {
            csv.row(List.of("告警ID", "级别"));
            csv.row(List.of("1", big.toString()));
            return 1;
        });
        byte[] gz = content.gzipped();
        jdbc.update("update report_run set content = ? where id = ?",
                java.util.Arrays.copyOf(gz, gz.length / 2), r);

        assertThatThrownBy(() -> mvc.perform(get("/api/v1/report-runs/{id}/file", r)
                .header(HttpHeaders.AUTHORIZATION, admin))).hasStackTraceContaining("Export aborted: report");
    }

    /**
     * 下载按运行快照的范围判断数据权限（最终审查修复 Important 2）：全租户计划生成一条运行后改为站点范围，只绑定该站点的
     * 用户能看到计划，但旧运行（全租户快照）下载 404、列表 canDownload 为 false；改范围后生成的新运行（站点快照）可下载。
     */
    @Test
    void downloadChecksRunSnapshotScope() throws Exception {
        long old = run("READY", null, "全租户", 0);
        String project = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '项目甲') "
                + "returning id", Long.class, tenant, project);
        String site = unique("s");
        long siteId = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '甲一站') "
                + "returning id", Long.class, tenant, projectId, site);
        // 管理员把计划改为站点范围（修改要求新旧两端都有权限，管理员合法）
        jdbc.update("update report_schedule set scope_site_id = ?, version = version + 1 where id = ?", siteId, schedule);
        ReportDefinition siteDef = new ReportDefinition(NAME, ReportType.ALARM_SUMMARY, json.readTree("{}"),
                new ScopeSnapshot(ReportDefinition.SCOPE_SITE, siteId, site, "甲一站"), "Asia/Shanghai",
                ReportFrequency.DAILY);
        long fresh = ReportTestSupport.run(jdbc, json, tenant, schedule, siteDef, START.plusSeconds(86400L),
                END.plusSeconds(86400L), "2026-12-16", Instant.now(), 0);
        ReportContent content = new ReportContent(1 << 20);
        ExportSupport.writeTo(content.writer(), csv -> {
            csv.row(List.of("告警ID", "级别"));
            return 0;
        });
        jdbc.update("update report_run set state = 'SENT', content = ?, size_bytes = ?, row_count = 0, "
                + "generated_at = now() where id = ?", content.gzipped(), content.uncompressedBytes(), fresh);
        String siteUserName = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", siteUserName).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                        .formatted(project, site)))
                .andExpect(status().isOk());
        String siteUser = bearer(login(siteUserName, TEST_PASSWORD));

        assertThat(download(siteUser, old).getStatus()).isEqualTo(404);
        assertThat(download(siteUser, fresh).getStatus()).isEqualTo(200);
        mvc.perform(get("/api/v1/report-schedules/{id}/runs", schedule).header(HttpHeaders.AUTHORIZATION, siteUser))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == %d)].canDownload".formatted(old)).value(false))
                .andExpect(jsonPath("$.items[?(@.id == %d)].canDownload".formatted(fresh)).value(true));
        // 租户管理员两条都可下载
        assertThat(download(admin, old).getStatus()).isEqualTo(200);
        assertThat(download(admin, fresh).getStatus()).isEqualTo(200);
    }

    /** 发送重试耗尽的 FAILED(SEND_ERROR) 有内容：可下载（最终审查修复 Important 3）。 */
    @Test
    void failedSendErrorWithContentDownloadable() throws Exception {
        long r = run("FAILED", "SEND_ERROR", "紧急", 0);

        assertThat(download(admin, r).getStatus()).isEqualTo(200);
        mvc.perform(get("/api/v1/report-schedules/{id}/runs", schedule).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].canDownload").value(true));
    }

    /** 没有内容：PENDING、TOO_LARGE、SKIPPED 都 409 REPORT_FILE_UNAVAILABLE。 */
    @Test
    void noContent409() throws Exception {
        long pending = run("PENDING", null, null, 0);
        long tooLarge = run("READY", "TOO_LARGE", null, 1);
        long skipped = run("SKIPPED", "OWNER_DISABLED", null, 2);
        for (long r : new long[]{pending, tooLarge, skipped}) {
            mvc.perform(get("/api/v1/report-runs/{id}/file", r).header(HttpHeaders.AUTHORIZATION, admin))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("REPORT_FILE_UNAVAILABLE"));
        }
    }
}
