package dev.conduit.server.report;

import dev.conduit.server.web.Localized;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.export.CsvWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;

/**
 * 一种报表类型的生成器（V0.6-C spec 3）：在负责人的数据权限与计划范围内取数，写 CSV 表头与各行，并在写行的同一遍中
 * 累计正文摘要。调用方（{@link ReportGenerationWorker}）已在计划租户的上下文中，enforce 下已设好
 * {@code AuthorizationContext(负责人快照, 类型的数据权限)}；BOM 由调用方写。
 */
public interface ReportGenerator {

    /** 摘要写库上限（UTF-8 字节）。 */
    int MAX_SUMMARY_BYTES = 8 * 1024;

    /** 负责的报表类型。 */
    ReportType type();

    /**
     * 生成：先按上限判断（超过抛 {@link RowLimitException}，此时还没有写出任何行），再写表头与各行。
     *
     * @return 数据行数与摘要
     * @throws IOException       写出失败（含内容超过字节上限时 {@code ReportContent.TooLargeException} 以外的 IO 错误）
     * @throws RowLimitException 行数超过上限
     */
    Generated generate(GenerationContext ctx, CsvWriter csv) throws IOException;

    /**
     * 生成所需的上下文。
     *
     * @param run        运行记录（周期起止、标签）
     * @param definition 入队时的报表定义快照
     * @param owner      执行身份（负责人；代入时为代入该租户的平台管理员）
     * @param scope      按编码重新解析出的范围
     * @param zone       计划时区（时间列与本地日）
     * @param texts      报表语言（负责人的界面语言）：列名、状态与摘要
     */
    record GenerationContext(ReportRun run, ReportDefinition definition, AuthPrincipal owner,
                             ReportScopeResolver.Resolved scope, ZoneId zone, Localized texts) {
    }

    /**
     * 生成结果。
     *
     * @param rows    数据行数（不含表头）
     * @param summary 正文摘要（纯文本）
     */
    record Generated(long rows, String summary) {
    }

    /** 生成前计数超过行数上限（spec 5.5）：不生成文件，记 TOO_LARGE。 */
    final class RowLimitException extends RuntimeException {
        private final long total;
        private final long limit;

        public RowLimitException(long total, long limit) {
            super("Report rows " + total + " exceed the limit " + limit);
            this.total = total;
            this.limit = limit;
        }

        /** 计数结果。 */
        public long total() {
            return total;
        }

        /** 上限。 */
        public long limit() {
            return limit;
        }
    }

    /**
     * 运行快照读不出来（定义或类型参数不合格，只在数据被直接改坏或旧快照与新规则不兼容时出现）：
     * FAILED(GENERATION_ERROR)，不重试。
     */
    final class CorruptSnapshotException extends RuntimeException {
        public CorruptSnapshotException(String what, Throwable cause) {
            super("Corrupt report snapshot: " + what + " (" + cause.getClass().getSimpleName() + ")", cause);
        }
    }

    /**
     * 按类型严格读取快照中的参数；不合格抛 {@link CorruptSnapshotException}（不按 400 记为 QUERY_ERROR）。
     */
    static ReportParams params(ObjectMapper json, ReportType type, JsonNode params) {
        try {
            return ReportRequestReader.params(json, type, params);
        } catch (RuntimeException e) {
            throw new CorruptSnapshotException("params", e);
        }
    }

    /**
     * 摘要写库前截到 8 KiB（UTF-8 字节，按码点边界，截断时末尾加「…」，总长不超过 8 KiB）。
     *
     * @param summary 摘要；null 原样返回
     */
    static String truncateSummary(String summary) {
        if (summary == null || summary.getBytes(StandardCharsets.UTF_8).length <= MAX_SUMMARY_BYTES) {
            return summary;
        }
        int budget = MAX_SUMMARY_BYTES - 3;   // 「…」占 3 字节
        StringBuilder out = new StringBuilder();
        int used = 0;
        for (int i = 0; i < summary.length(); ) {
            int cp = summary.codePointAt(i);
            int len = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (used + len > budget) {
                break;
            }
            out.appendCodePoint(cp);
            used += len;
            i += Character.charCount(cp);
        }
        return out.append('…').toString();
    }
}
