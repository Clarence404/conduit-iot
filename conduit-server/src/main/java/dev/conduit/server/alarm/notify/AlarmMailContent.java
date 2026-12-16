package dev.conduit.server.alarm.notify;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 告警邮件的主题与正文（V0.5-B spec 5.2、5.3）：级别、规则名、设备名与 Key、产品、站点、告警说明、时刻（站点时区）、
 * 告警详情链接（公开地址未配置时不带）。输入 {@link Facts} 只有展示字段，不含任何密钥、令牌。纯函数，无副作用。
 */
public final class AlarmMailContent {

    /** 主题中不允许的字符：控制字符与 Unicode 行 / 段分隔符。 */
    private static final java.util.regex.Pattern CONTROL = java.util.regex.Pattern.compile("[\\p{Cc}\\u2028\\u2029]");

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

    /** 告警开启邮件。 */
    public static Mail opened(Facts f, String publicUrl) {
        StringBuilder b = header(f, "告警已开启");
        b.append("开启时刻：").append(time(f.openedAt(), f.zone())).append('\n');
        if (f.openValue() != null) {
            b.append("触发值：").append(f.openValue()).append('\n');
        }
        return new Mail(subject(f, "告警开启"), footer(b, f, publicUrl));
    }

    /** 告警恢复邮件。 */
    public static Mail recovered(Facts f, String publicUrl) {
        StringBuilder b = header(f, "告警已恢复");
        b.append("开启时刻：").append(time(f.openedAt(), f.zone())).append('\n');
        if (f.recoveredAt() != null) {
            b.append("恢复时刻：").append(time(f.recoveredAt(), f.zone())).append('\n');
        }
        if (f.recoverValue() != null) {
            b.append("恢复时的值：").append(f.recoverValue()).append('\n');
        }
        if (f.recoverReason() != null) {
            b.append("恢复原因：").append(f.recoverReason()).append('\n');
        }
        return new Mail(subject(f, "告警恢复"), footer(b, f, publicUrl));
    }

    /**
     * 合并邮件：窗口内被合并的事件次数与告警当前状态（{@code f} 为该（规则，设备）最新的一条告警）。
     *
     * @param opened    被合并的开启次数
     * @param recovered 被合并的恢复次数
     * @param since     统计起点（上一封邮件发出时刻），未知时为 null
     */
    public static Mail digest(Facts f, int opened, int recovered, Instant since, String publicUrl) {
        StringBuilder b = header(f, "告警汇总");
        b.append(since == null ? "近期" : "自 " + time(since, f.zone()) + " 以来")
                .append("：开启 ").append(opened).append(" 次、恢复 ").append(recovered).append(" 次\n");
        b.append("当前状态：").append(state(f)).append('\n');
        b.append("最近一次开启：").append(time(f.openedAt(), f.zone())).append('\n');
        if (f.recoveredAt() != null) {
            b.append("最近一次恢复：").append(time(f.recoveredAt(), f.zone())).append('\n');
        }
        return new Mail(subject(f, "告警汇总（开启 " + opened + " 次、恢复 " + recovered + " 次）"),
                footer(b, f, publicUrl));
    }

    /**
     * 告警指派邮件（V0.6-B spec 3.2）：只发给被指派人。主题「[告警指派] &lt;规则名&gt; · &lt;设备名&gt;」（去控制字符），
     * 正文同开启邮件，另加被指派人、指派人与备注（备注为空时不写这一行）。
     *
     * @param assigneeName 被指派人的显示名（未填时由调用方给用户名）
     * @param assignedBy   指派操作人
     * @param note         指派备注；可为 null
     */
    public static Mail assigned(Facts f, String assigneeName, String assignedBy, String note, String publicUrl) {
        StringBuilder b = header(f, "告警已指派给你");
        b.append("开启时刻：").append(time(f.openedAt(), f.zone())).append('\n');
        if (f.openValue() != null) {
            b.append("触发值：").append(f.openValue()).append('\n');
        }
        b.append("当前状态：").append(state(f)).append('\n');
        b.append("被指派人：").append(nz(assigneeName)).append('\n');
        b.append("指派人：").append(nz(assignedBy)).append('\n');
        if (note != null) {
            b.append("备注：").append(note).append('\n');
        }
        link(b, f, publicUrl);
        b.append('\n').append("此邮件由 Conduit IoT 自动发送。\n");
        return new Mail(oneLine("[告警指派] " + f.ruleName() + " · " + nz(f.deviceName())), b.toString());
    }

    /**
     * 邮件主题。规则名与设备名由用户填写，先去掉回车、换行等控制字符与 Unicode 行 / 段分隔符（换成空格）：
     * 主题是邮件头，带换行的名称可能被当作头部注入或让主题断行。
     */
    private static String subject(Facts f, String what) {
        return oneLine("[" + severity(f.severity()) + "] " + what + "：" + f.ruleName() + " - " + nz(f.deviceName()));
    }

    /** 把控制字符（C0、DEL、C1）与 U+2028 / U+2029 换成空格。 */
    static String oneLine(String s) {
        return CONTROL.matcher(s).replaceAll(" ");
    }

    private static StringBuilder header(Facts f, String title) {
        StringBuilder b = new StringBuilder();
        b.append(title).append('\n').append('\n');
        b.append("级别：").append(severity(f.severity())).append('\n');
        b.append("规则：").append(f.ruleName()).append('\n');
        b.append("设备：").append(nz(f.deviceName())).append("（").append(nz(f.deviceKey())).append("）\n");
        b.append("产品：").append(nz(f.productName())).append('\n');
        b.append("站点：").append(nz(f.siteName())).append('\n');
        if (f.openMessage() != null) {
            b.append("说明：").append(f.openMessage()).append('\n');
        }
        return b;
    }

    /** 补上告警详情链接（公开地址非空时）与落款。 */
    private static String footer(StringBuilder b, Facts f, String publicUrl) {
        link(b, f, publicUrl);
        b.append('\n').append("此邮件由 Conduit IoT 自动发送；同一规则与设备的后续变化会合并到一封汇总邮件。\n");
        return b.toString();
    }

    /** 告警详情链接（公开地址非空时）。 */
    private static void link(StringBuilder b, Facts f, String publicUrl) {
        if (publicUrl != null && !publicUrl.isBlank()) {
            b.append('\n').append("告警详情：").append(publicUrl.strip().replaceAll("/+$", ""))
                    .append("/alarms/").append(f.alarmId()).append('\n');
        }
    }

    /** 当前状态：活跃 / 已恢复（待确认）/ 已关闭。 */
    static String state(Facts f) {
        if ("ACTIVE".equals(f.status())) {
            return "活跃";
        }
        return f.closedAt() != null ? "已关闭" : "已恢复（待确认）";
    }

    /** 级别的中文名：紧急 / 重要 / 次要。 */
    static String severity(String s) {
        return switch (s == null ? "" : s) {
            case "CRITICAL" -> "紧急";
            case "MAJOR" -> "重要";
            case "MINOR" -> "次要";
            default -> nz(s);
        };
    }

    private static String time(Instant t, ZoneId zone) {
        return t == null ? "—" : TIME.format(t.atZone(zone)) + "（" + zone.getId() + "）";
    }

    private static String nz(String s) {
        return s == null ? "—" : s;
    }
}
