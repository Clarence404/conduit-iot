package dev.conduit.server.web;

import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * 按语言取文字的入口（国际化 B）。语言只跟着人走：请求内用 {@link #current()}（{@code Accept-Language}），
 * 后台任务用 {@link #of(String)}（相关账号保存的界面语言 {@code app_user.locale}，空为中文）。
 */
@Component
public class Texts {

    private final Localized zh;
    private final Localized en;

    public Texts(ErrorMessages messages) {
        this.zh = new Localized(messages, ConduitLocaleResolver.ZH_CN);
        this.en = new Localized(messages, ConduitLocaleResolver.EN);
    }

    /** 本次请求的语言；请求之外为中文以外的缺省时按同一规则归一（只有主语言为 en 才是英文）。 */
    public Localized current() {
        return in(LocaleContextHolder.getLocale());
    }

    /** 账号保存的语言标签；null、空白或不认识的为中文。 */
    public Localized of(String tag) {
        return tag == null ? zh : in(Locale.forLanguageTag(tag));
    }

    private Localized in(Locale locale) {
        return ConduitLocaleResolver.EN.getLanguage().equals(locale.getLanguage()) ? en : zh;
    }
}
