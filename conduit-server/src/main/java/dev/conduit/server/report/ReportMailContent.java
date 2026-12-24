package dev.conduit.server.report;

import dev.conduit.server.web.Localized;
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
     * @param t          报表语言（运行上记的，与附件、摘要一致）
     */
    public static Mail compose(ReportDefinition d, ReportRun run, long scheduleId, Attachment attachment,
                               String publicUrl, Localized t) {
        String subject = t.get("mail.report.subject", MailText.oneLine(d.name() == null ? "" : d.name()),
                MailText.oneLine(run.getPeriodLabel()));
        ZoneId zone = zone(d.timezone());
        StringBuilder b = new StringBuilder();
        line(b, t, "mail.report.name", d.name());
        line(b, t, "mail.report.type", switch (d.type()) {
            case ALARM_SUMMARY -> t.get("mail.report.type.ALARM_SUMMARY");
            case DEVICE_STATUS -> t.get("mail.report.type.DEVICE_STATUS");
            case TELEMETRY -> t.get("mail.report.type.TELEMETRY");
        });
        line(b, t, "mail.report.scope", scope(d.scope(), t));
        line(b, t, "mail.report.period", at(run.getPeriodStart(), zone, MINUTE), at(run.getPeriodEnd(), zone, MINUTE),
                zone.getId());
        if (run.getGeneratedAt() != null) {
            line(b, t, "mail.report.generatedAt", at(run.getGeneratedAt(), zone, SECOND));
        }
        if (attachment != Attachment.TOO_LARGE && run.getRowCount() != null) {
            line(b, t, "mail.report.rows", run.getRowCount());
        }
        b.append('\n');
        String summary = run.getSummary();
        if (attachment == Attachment.TOO_LARGE) {
            b.append(summary == null || summary.isBlank() ? t.get("summary.tooLarge") : summary).append('\n');
        } else {
            if (summary != null && !summary.isBlank()) {
                b.append(summary).append('\n');
            }
            if (d.type() == ReportType.DEVICE_STATUS) {
                line(b, t, "mail.report.snapshot");
            }
            b.append('\n');
            if (attachment == Attachment.ATTACHED) {
                line(b, t, "mail.report.attached");
            } else {
                long size = run.getSizeBytes() == null ? 0 : run.getSizeBytes();
                line(b, t, "mail.report.tooBigToAttach", String.format(Locale.ROOT, "%.1f", size / MIB));
            }
        }
        if (publicUrl != null && !publicUrl.isBlank()) {
            String base = publicUrl.strip();
            while (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            b.append('\n');
            line(b, t, "mail.report.link", base + "/reports/" + scheduleId);
        }
        return new Mail(subject, b.toString());
    }

    private static void line(StringBuilder b, Localized t, String key, Object... args) {
        b.append(t.get(key, args)).append('\n');
    }

    private static String scope(ScopeSnapshot s, Localized t) {
        if (s == null || ReportDefinition.SCOPE_TENANT.equals(s.type())) {
            return t.get("mail.report.scope.tenant");
        }
        String name = s.name() != null ? s.name() : s.code();
        return ReportDefinition.SCOPE_SITE.equals(s.type()) ? t.get("mail.report.scope.site", name)
                : t.get("mail.report.scope.project", name);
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
