package dev.conduit.server.notification;

import java.util.regex.Pattern;

/**
 * 邮件文本工具（V0.6-C spec 3.4，由告警邮件迁出，告警与报表邮件共用）。纯函数，无状态。
 * <ul>
 *   <li>{@link #oneLine}：主题单行化。主题是邮件头，名称等用户填写的内容带换行时可能被当作头部注入或让主题断行。</li>
 *   <li>{@link #describe}：异常的简短说明，写库与日志都用它，不泄露邮件地址。</li>
 * </ul>
 */
public final class MailText {

    /** 主题中不允许的字符：控制字符（C0、DEL、C1）与 Unicode 行 / 段分隔符。 */
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\u2028\\u2029]");
    /** 异常消息中的邮件地址（SMTP 异常常带收件人）。 */
    private static final Pattern ADDRESS = Pattern.compile("[^\\s<>\"',;:()\\[\\]]+@[^\\s<>\"',;:()\\[\\]]+");
    /** {@link #describe} 的最大长度。 */
    private static final int ERROR_LEN = 200;

    private MailText() {
    }

    /** 把控制字符（C0、DEL、C1）与 U+2028 / U+2029 换成空格。 */
    public static String oneLine(String s) {
        return CONTROL.matcher(s).replaceAll(" ");
    }

    /** 异常的简短说明：类型与消息，去掉邮件地址与控制字符，截断到 200 个字符（写库与日志都用它）。 */
    public static String describe(Throwable e) {
        String msg = e.getMessage() == null ? "" : ": " + e.getMessage();
        String s = ADDRESS.matcher(e.getClass().getSimpleName() + msg).replaceAll("<address>")
                .replaceAll("[\\p{Cntrl}]", " ");
        return s.length() > ERROR_LEN ? s.substring(0, ERROR_LEN) : s;
    }
}
