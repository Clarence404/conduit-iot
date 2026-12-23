package dev.conduit.server.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.LocaleResolver;

import java.util.List;
import java.util.Locale;

/**
 * 请求语言解析（国际化 A）：只支持 zh-CN（缺省）与 en。只看 {@code Accept-Language} 首选条目（权重最高的一项）
 * 的主语言：为 {@code en} 时取英文，其余一切（缺失、zh-TW、fr、{@code *}、格式错误）取 zh-CN。不读账号保存的语言
 * （界面已按账号语言发送该头）。
 * <p>
 * 直接解析请求头而不用 {@code request.getLocales()}：后者在没有该头或该头无法解析时返回容器的缺省语言，
 * 结果随部署主机的系统语言变化。注册为名为 {@code localeResolver} 的 Bean（见 {@code I18nConfig}）。
 */
public class ConduitLocaleResolver implements LocaleResolver {

    public static final Locale ZH_CN = Locale.SIMPLIFIED_CHINESE;
    public static final Locale EN = Locale.ENGLISH;

    @Override
    public Locale resolveLocale(HttpServletRequest request) {
        return resolve(request.getHeader("Accept-Language"));
    }

    /** 按 Accept-Language 头的值解析；null、空白或格式错误为 zh-CN。 */
    static Locale resolve(String header) {
        if (header == null || header.isBlank()) {
            return ZH_CN;
        }
        List<Locale.LanguageRange> ranges;
        try {
            // 按权重降序；权重相同保持原顺序
            ranges = Locale.LanguageRange.parse(header);
        } catch (IllegalArgumentException e) {
            return ZH_CN;
        }
        for (Locale.LanguageRange r : ranges) {
            if (r.getWeight() <= 0) {
                continue;
            }
            String range = r.getRange();
            int dash = range.indexOf('-');
            String primary = dash < 0 ? range : range.substring(0, dash);
            return "en".equalsIgnoreCase(primary) ? EN : ZH_CN;
        }
        return ZH_CN;
    }

    /** 语言只由请求头决定，不支持在服务端改写。 */
    @Override
    public void setLocale(HttpServletRequest request, HttpServletResponse response, Locale locale) {
        throw new UnsupportedOperationException("语言由 Accept-Language 请求头决定");
    }
}
