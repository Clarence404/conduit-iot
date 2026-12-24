package dev.conduit.server.web;

import java.util.List;
import java.util.Locale;

/**
 * 某一种语言的取文字工具（国际化 B），由 {@link Texts} 给出。邮件、CSV、报表等一次输出从头到尾用同一个实例，语言不会中途变化。
 * 不可变，线程安全。
 */
public final class Localized {

    private final ErrorMessages messages;
    private final Locale locale;

    Localized(ErrorMessages messages, Locale locale) {
        this.messages = messages;
        this.locale = locale;
    }

    /** 本实例的语言（zh-CN 或 en）。 */
    public Locale locale() {
        return locale;
    }

    /** 语言标签 {@code zh-CN} / {@code en}（与账号保存的取值相同）。 */
    public String tag() {
        return locale.toLanguageTag();
    }

    /** 目录文字；缺键时为键名（并记 WARN）。参数规整同 {@link ErrorMessages#resolve}。 */
    public String get(String key, Object... args) {
        return messages.resolve(key, key, args, locale);
    }

    /** 以 {@code |} 分隔的一组文字（CSV 列头）；各项不得含 {@code |}。 */
    public List<String> list(String key) {
        return List.of(get(key).split("\\|", -1));
    }

    /**
     * 库里系统写的中文按本语言显示（见 {@link StoredText}）。中文、null、识别不出或按中文重新成句与原文不一致的，一律返回原文。
     */
    public String stored(String text) {
        if (text == null || !ConduitLocaleResolver.EN.equals(locale)) {
            return text;
        }
        LocalizedMessage m = StoredText.recognize(text);
        if (m == null) {
            return text;
        }
        Object[] args = m.args().toArray();
        return text.equals(messages.resolve(m.key(), m.key(), args, ConduitLocaleResolver.ZH_CN))
                ? messages.resolve(m.key(), m.key(), args, locale) : text;
    }
}
