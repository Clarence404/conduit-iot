package dev.conduit.server.report;

import dev.conduit.server.notification.MailText;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * 报表邮件的主题与正文（V0.6-C spec 10、5.4、5.5）。纯函数，无状态。
 * <ul>
 *   <li>主题 {@code [报表] <名称> · <周期标签>}，名称经 {@link MailText#oneLine} 去掉控制字符与 U+2028 / U+2029（防头部注入）。</li>
 *   <li>正文：名称、类型、范围、周期（计划时区的起止时刻与时区名）、生成时刻、行数、摘要；设备状态另注明快照；
 *   附件说明（见附件 / 文件较大请登录平台下载 / 超过上限）；{@code public-url} 非空时附 {@code <public-url>/reports/<计划 id>}。</li>
 * </ul>
 * 名称、范围、时区一律取运行的定义快照（与附件文件名、下载一致），不含任何令牌。
 */
public final class ReportMailContent {

    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter SECOND = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final double MIB = 1024.0 * 1024.0;

    /** 附件处理方式。 */
    public enum Attachment {
        /** 未压缩 CSV 不超过附件上限，作附件。 */
        ATTACHED,
        /** 超过附件上限（未超内容上限）：不带附件，正文提示登录平台下载。 */
        TOO_BIG_TO_ATTACH,
        /** 生成阶段超限（TOO_LARGE），没有文件：正文说明上限。 */
        TOO_LARGE
    }

    /** 一封邮件的主题与正文。 */
    public record Mail(String subject, String body) {
    }

    private ReportMailContent() {
    }

    /**
     * 组装报表邮件。
     *
     * @param d          运行的定义快照
     * @param run        运行（周期、标签、生成时刻、行数、未压缩字节数、摘要）
     * @param scheduleId 计划 id（详情链接）
     * @param attachment 附件处理方式
     * @param publicUrl  平台对外地址（{@code conduit.notification.public-url}）；空白时不附链接
     */
    public static Mail compose(ReportDefinition d, ReportRun run, long scheduleId, Attachment attachment,
                               String publicUrl) {
        String subject = "[报表] " + MailText.oneLine(d.name() == null ? "" : d.name()) + " · "
                + MailText.oneLine(run.getPeriodLabel());
        ZoneId zone = zone(d.timezone());
        StringBuilder b = new StringBuilder();
        b.append("报表：").append(d.name()).append('\n');
        b.append("类型：").append(d.type().label()).append('\n');
        b.append("范围：").append(scope(d.scope())).append('\n');
        b.append("周期：").append(at(run.getPeriodStart(), zone, MINUTE)).append(" ～ ")
                .append(at(run.getPeriodEnd(), zone, MINUTE)).append('（').append(zone.getId()).append("）\n");
        if (run.getGeneratedAt() != null) {
            b.append("生成时刻：").append(at(run.getGeneratedAt(), zone, SECOND)).append('\n');
        }
        if (attachment != Attachment.TOO_LARGE && run.getRowCount() != null) {
            b.append("行数：").append(run.getRowCount()).append('\n');
        }
        b.append('\n');
        String summary = run.getSummary();
        if (attachment == Attachment.TOO_LARGE) {
            b.append(summary == null || summary.isBlank()
                    ? "报表超过上限，未生成文件，请缩小范围或改用筛选后导出" : summary).append('\n');
        } else {
            if (summary != null && !summary.isBlank()) {
                b.append(summary).append('\n');
            }
            if (d.type() == ReportType.DEVICE_STATUS) {
                b.append("设备状态为生成时刻的快照，不是周期末的状态。\n");
            }
            b.append('\n');
            if (attachment == Attachment.ATTACHED) {
                b.append("报表文件见附件。\n");
            } else {
                long size = run.getSizeBytes() == null ? 0 : run.getSizeBytes();
                b.append("文件较大（").append(String.format(Locale.ROOT, "%.1f", size / MIB)).append(" MiB），请登录平台下载。\n");
            }
        }
        if (publicUrl != null && !publicUrl.isBlank()) {
            String base = publicUrl.strip();
            while (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            b.append("\n详情：").append(base).append("/reports/").append(scheduleId).append('\n');
        }
        return new Mail(subject, b.toString());
    }

    private static String scope(ScopeSnapshot s) {
        if (s == null || ReportDefinition.SCOPE_TENANT.equals(s.type())) {
            return "全租户";
        }
        String label = ReportDefinition.SCOPE_SITE.equals(s.type()) ? "站点：" : "项目：";
        return label + (s.name() != null ? s.name() : s.code());
    }

    private static ZoneId zone(String tz) {
        try {
            return ReportZones.parse(tz);
        } catch (RuntimeException e) {
            return ReportZones.DEFAULT;
        }
    }

    private static String at(OffsetDateTime t, ZoneId zone, DateTimeFormatter f) {
        return t == null ? "—" : t.atZoneSameInstant(zone).format(f);
    }
}
