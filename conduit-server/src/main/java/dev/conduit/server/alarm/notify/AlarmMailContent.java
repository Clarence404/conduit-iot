package dev.conduit.server.alarm.notify;

import dev.conduit.server.web.Localized;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import static dev.conduit.server.notification.MailText.oneLine;

/**
 * 告警邮件的主题与正文（V0.5-B spec 5.2、5.3）：级别、规则名、设备名与 Key、产品、站点、告警说明、时刻（站点时区）、
 * 告警详情链接（公开地址未配置时不带）。输入 {@link Facts} 只有展示字段，不含任何密钥、令牌。纯函数，无副作用。
 */
public final class AlarmMailContent {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private AlarmMailContent() {
    }

    /**
     * 邮件用到的告警事实（来自告警、设备、产品、站点）。
     *
     * @param severity    CRITICAL / MAJOR / MINOR
     * @param zone        站点时区（未配置时由调用方给缺省值）
     * @param status      告警库中状态 ACTIVE / RECOVERED
     * @param closedAt    关闭时刻；未关闭为 null
     * @param recoveredAt 恢复时刻；未恢复为 null
     */
    public record Facts(long alarmId, String severity, String ruleName, String deviceName, String deviceKey,
                        String productName, String siteName, ZoneId zone, String status, Instant closedAt,
                        Instant openedAt, String openValue, String openMessage, Instant recoveredAt,
                        String recoverValue, String recoverReason) {
    }

    /** 一封邮件：主题与纯文本正文。 */
    public record Mail(String subject, String body) {
    }

    /** 告警开启邮件。{@code t} 为收件人的语言（下同）。 */
    public static Mail opened(Facts f, String publicUrl, Localized t) {
        StringBuilder b = header(f, "mail.alarm.opened.title", t);
        line(b, t, "mail.alarm.openedAt", time(f.openedAt(), f.zone(), t));
        optional(b, t, "mail.alarm.openValue", t.stored(f.openValue()));
        return new Mail(subject(f, t.get("mail.alarm.opened.subject"), t), footer(b, f, publicUrl, t));
    }

    /** 告警恢复邮件。 */
    public static Mail recovered(Facts f, String publicUrl, Localized t) {
        StringBuilder b = header(f, "mail.alarm.recovered.title", t);
        line(b, t, "mail.alarm.openedAt", time(f.openedAt(), f.zone(), t));
        if (f.recoveredAt() != null) {
            line(b, t, "mail.alarm.recoveredAt", time(f.recoveredAt(), f.zone(), t));
        }
        optional(b, t, "mail.alarm.recoverValue", t.stored(f.recoverValue()));
        optional(b, t, "mail.alarm.recoverReason", t.stored(f.recoverReason()));
        return new Mail(subject(f, t.get("mail.alarm.recovered.subject"), t), footer(b, f, publicUrl, t));
    }

    /**
     * 合并邮件：窗口内被合并的事件次数与告警当前状态（{@code f} 为该（规则，设备）最新的一条告警）。
     *
     * @param opened    被合并的开启次数
     * @param recovered 被合并的恢复次数
     * @param since     统计起点（上一封邮件发出时刻），未知时为 null
     */
    public static Mail digest(Facts f, int opened, int recovered, Instant since, String publicUrl, Localized t) {
        StringBuilder b = header(f, "mail.alarm.digest.title", t);
        if (since == null) {
            line(b, t, "mail.alarm.digest.recent", opened, recovered);
        } else {
            line(b, t, "mail.alarm.digest.since", time(since, f.zone(), t), opened, recovered);
        }
        line(b, t, "mail.alarm.currentState", state(f, t));
        line(b, t, "mail.alarm.digest.lastOpened", time(f.openedAt(), f.zone(), t));
        if (f.recoveredAt() != null) {
            line(b, t, "mail.alarm.digest.lastRecovered", time(f.recoveredAt(), f.zone(), t));
        }
        return new Mail(subject(f, t.get("mail.alarm.digest.subject", opened, recovered), t),
                footer(b, f, publicUrl, t));
    }

    /**
     * 告警指派邮件（V0.6-B spec 3.2）：只发给被指派人。主题「[告警指派] &lt;规则名&gt; · &lt;设备名&gt;」（去控制字符），
     * 正文同开启邮件，另加被指派人、指派人与备注（备注为空时不写这一行）。
     *
     * @param assigneeName 被指派人的显示名（未填时由调用方给用户名）
     * @param assignedBy   指派操作人
     * @param note         指派备注；可为 null
     */
    public static Mail assigned(Facts f, String assigneeName, String assignedBy, String note, String publicUrl,
                                Localized t) {
        StringBuilder b = header(f, "mail.alarm.assigned.title", t);
        line(b, t, "mail.alarm.openedAt", time(f.openedAt(), f.zone(), t));
        optional(b, t, "mail.alarm.openValue", t.stored(f.openValue()));
        line(b, t, "mail.alarm.currentState", state(f, t));
        line(b, t, "mail.alarm.assignee", nz(assigneeName));
        line(b, t, "mail.alarm.assignedBy", nz(assignedBy));
        optional(b, t, "mail.alarm.note", note);
        link(b, f, publicUrl, t);
        b.append('\n').append(t.get("mail.footer")).append('\n');
        return new Mail(oneLine(t.get("mail.alarm.assigned.subject", f.ruleName(), nz(f.deviceName()))), b.toString());
    }

    /**
     * 邮件主题。规则名与设备名由用户填写，先去掉回车、换行等控制字符与 Unicode 行 / 段分隔符（换成空格）：
     * 主题是邮件头，带换行的名称可能被当作头部注入或让主题断行。
     */
    private static String subject(Facts f, String what, Localized t) {
        return oneLine(t.get("mail.alarm.subject", severity(f.severity(), t), what, f.ruleName(), nz(f.deviceName())));
    }

    private static StringBuilder header(Facts f, String titleKey, Localized t) {
        StringBuilder b = new StringBuilder();
        b.append(t.get(titleKey)).append('\n').append('\n');
        line(b, t, "mail.alarm.severity", severity(f.severity(), t));
        line(b, t, "mail.alarm.rule", f.ruleName());
        line(b, t, "mail.alarm.device", nz(f.deviceName()), nz(f.deviceKey()));
        line(b, t, "mail.alarm.product", nz(f.productName()));
        line(b, t, "mail.alarm.site", nz(f.siteName()));
        optional(b, t, "mail.alarm.message", t.stored(f.openMessage()));
        return b;
    }

    private static void line(StringBuilder b, Localized t, String key, Object... args) {
        b.append(t.get(key, args)).append('\n');
    }

    /** 值为 null 时不写这一行。 */
    private static void optional(StringBuilder b, Localized t, String key, String value) {
        if (value != null) {
            line(b, t, key, value);
        }
    }

    /** 补上告警详情链接（公开地址非空时）与落款。 */
    private static String footer(StringBuilder b, Facts f, String publicUrl, Localized t) {
        link(b, f, publicUrl, t);
        b.append('\n').append(t.get("mail.alarm.footer")).append('\n');
        return b.toString();
    }

    /** 告警详情链接（公开地址非空时）。 */
    private static void link(StringBuilder b, Facts f, String publicUrl, Localized t) {
        if (publicUrl != null && !publicUrl.isBlank()) {
            b.append('\n');
            line(b, t, "mail.alarm.link", publicUrl.strip().replaceAll("/+$", "") + "/alarms/" + f.alarmId());
        }
    }

    /** 当前状态：活跃 / 已恢复（待确认）/ 已关闭。 */
    static String state(Facts f, Localized t) {
        if ("ACTIVE".equals(f.status())) {
            return t.get("mail.alarm.state.active");
        }
        return t.get(f.closedAt() != null ? "mail.alarm.state.closed" : "mail.alarm.state.recovered");
    }

    /** 级别名称：紧急 / 重要 / 次要；不认识的原样返回。 */
    public static String severity(String s, Localized t) {
        return switch (s == null ? "" : s) {
            case "CRITICAL" -> t.get("mail.severity.CRITICAL");
            case "MAJOR" -> t.get("mail.severity.MAJOR");
            case "MINOR" -> t.get("mail.severity.MINOR");
            default -> nz(s);
        };
    }

    private static String time(Instant at, ZoneId zone, Localized t) {
        return at == null ? "—" : t.get("mail.time", TIME.format(at.atZone(zone)), zone.getId());
    }

    private static String nz(String s) {
        return s == null ? "—" : s;
    }
}
