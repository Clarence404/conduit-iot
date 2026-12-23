package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.export.ExportSupport;
import dev.conduit.server.web.ApiException;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/**
 * 报表运行文件下载 {@code GET /api/v1/report-runs/{id}/file}（V0.6-C spec 8、9.2）。
 * <p>权限：网关登记为 {@code report.read}（越权 404）；服务内另要求下载者在计划当前范围上持有 {@code report.read}，<b>且</b>在
 * 运行快照的范围上持有快照类型的数据权限（{@link ReportAccess#canDownloadRun}）——文件是以负责人权限按快照范围生成的，
 * 只凭 {@code report.read}、或只按计划当前（可能已改窄的）范围判断，都会绕过数据权限。
 * 运行不存在、其他租户或无权一律 404；没有内容（未生成、TOO_LARGE 等）409 {@code REPORT_FILE_UNAVAILABLE}。
 * <p>响应头同 V0.6-B 导出（{@code text/csv; charset=UTF-8}、{@code Cache-Control: no-store}、RFC 5987 文件名
 * {@code <名称>-<周期标签>.csv}，名称取运行快照）；服务端解压后流式写出（内容含 BOM）。每次下载一行 INFO（运行 id、操作人）。
 * <p>写出途中：客户端断开记 INFO 后正常返回；库中内容损坏（gzip 读失败）记 ERROR 并中断连接（同导出的中途失败，
 * {@link ExportSupport#aborted}），不返回 200 加截断的文件。
 */
@Tag(name = "报表运行")
@RestController
public class ReportRunController {

    private static final Logger log = LoggerFactory.getLogger(ReportRunController.class);

    private final ReportRunMapper runs;
    private final ReportScheduleMapper schedules;
    private final ReportAccess access;

    public ReportRunController(ReportRunMapper runs, ReportScheduleMapper schedules, ReportAccess access) {
        this.runs = runs;
        this.schedules = schedules;
        this.access = access;
    }

    /** 下载运行的 CSV 文件。 */
    @GetMapping("/api/v1/report-runs/{id}/file")
    public void file(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id, HttpServletResponse response)
            throws IOException {
        ReportRun run = runs.selectById(id);
        ReportSchedule schedule = run == null ? null : schedules.selectById(run.getScheduleId());
        if (schedule == null || !access.canDownloadRun(schedule, run.getDefinition())) {
            throw ApiException.legacyNotFound("运行记录不存在");
        }
        byte[] content = runs.selectContent(id);
        if (content == null) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "该运行没有可下载的文件", "REPORT_FILE_UNAVAILABLE");
        }
        JsonNode name = run.getDefinition() == null ? null : run.getDefinition().get("name");
        String fileName = ReportFiles.fileName(name == null || name.isNull() ? schedule.getName() : name.asText(),
                run.getPeriodLabel());
        ExportSupport.attachment(response, fileName);
        try {
            ReportContent.inflateTo(content, response.getOutputStream());
        } catch (ReportContent.CorruptContentException e) {
            // 库中内容不是合法的 gzip（只可能是数据被直接改坏）：响应可能已部分写出，不能返回 200 加截断的文件，
            // 也不能追加错误 JSON——与导出的中途失败相同，抛出不带 cause 的中断异常，由容器断开连接
            log.error("Report file content is corrupt, download aborted: run={} user={} error={}", id,
                    actor.username(), e.getMessage());
            throw ExportSupport.aborted("report");
        } catch (IOException e) {
            log.info("Report file download aborted: run={} user={}", id, actor.username());
            return;
        }
        log.info("Report file downloaded: run={} user={}", id, actor.username());
    }
}
