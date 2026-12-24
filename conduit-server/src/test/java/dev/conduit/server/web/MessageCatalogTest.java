package dev.conduit.server.web;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 错误目录 {@code i18n/messages_zh_CN.properties} 与 {@code i18n/messages_en.properties} 的一致性：
 * 键集合相同、无空值、英文无中文、占位符一致、单引号按 MessageFormat 转义，以及参数规整（数字不分组、列表按语言连接）。
 */
class MessageCatalogTest {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\d+)}");
    /** 中日韩统一表意文字、CJK 标点与全角符号。 */
    private static final Pattern CJK = Pattern.compile("[\\u3000-\\u303F\\u3400-\\u9FFF\\uFF00-\\uFFEF]");

    static Map<String, String> load(String name) {
        try (InputStream in = MessageCatalogTest.class.getClassLoader().getResourceAsStream("i18n/" + name)) {
            assertThat(in).as(name).isNotNull();
            Properties p = new Properties();
            p.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            Map<String, String> out = new TreeMap<>();
            p.forEach((k, v) -> out.put((String) k, (String) v));
            return out;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private final Map<String, String> zh = load("messages_zh_CN.properties");
    private final Map<String, String> en = load("messages_en.properties");

    @Test
    void sameKeys() {
        assertThat(en.keySet()).isEqualTo(zh.keySet());
        assertThat(zh).isNotEmpty();
    }

    @Test
    void noBlankValues() {
        zh.forEach((k, v) -> assertThat(v).as("zh " + k).isNotBlank());
        en.forEach((k, v) -> assertThat(v).as("en " + k).isNotBlank());
    }

    @Test
    void englishHasNoCjk() {
        en.forEach((k, v) -> assertThat(CJK.matcher(v).find()).as("en " + k + " = " + v).isFalse());
    }

    @Test
    void placeholdersMatch() {
        zh.forEach((k, v) -> assertThat(placeholders(en.get(k))).as(k).isEqualTo(placeholders(v)));
    }

    @Test
    void apostrophesEscaped() {
        for (Map<String, String> catalog : List.of(zh, en)) {
            catalog.forEach((k, v) -> {
                assertThat(v.replace("''", "")).as(k + " 有未成对的单引号").doesNotContain("'");
                Set<Integer> idx = placeholders(v);
                int n = idx.isEmpty() ? 0 : idx.stream().max(Integer::compare).get() + 1;
                Object[] args = new Object[n];
                for (int i = 0; i < n; i++) {
                    args[i] = "\u0001" + i + "\u0001";
                }
                String formatted = new MessageFormat(v, Locale.ROOT).format(args);
                String withoutArgs = formatted.replaceAll("\u0001\\d+\u0001", "");
                String expected = v.replace("''", "'").replaceAll("\\{\\d+}", "");
                assertThat(withoutArgs).as(k).isEqualTo(expected);
            });
        }
    }

    /** 迁移期的临时键 {@code message.legacy}（原样透传现成文字）已随旧工厂删除（国际化 A Task 8）。 */
    @Test
    void noLegacyKey() {
        assertThat(zh).doesNotContainKey("message.legacy");
        assertThat(en).doesNotContainKey("message.legacy");
    }

    @Test
    void numbersNotGrouped() {
        Object[] args = ErrorMessages.normalizeArgs(new Object[] {10000, 1234567L}, ConduitLocaleResolver.ZH_CN);
        assertThat(new MessageFormat("上限 {0}，共 {1}", ConduitLocaleResolver.ZH_CN).format(args))
                .isEqualTo("上限 10000，共 1234567");
        Object[] en = ErrorMessages.normalizeArgs(new Object[] {10000}, ConduitLocaleResolver.EN);
        assertThat(new MessageFormat("limit {0}", ConduitLocaleResolver.EN).format(en)).isEqualTo("limit 10000");
    }

    @Test
    void listsJoinedByLocale() {
        assertThat(ErrorMessages.normalizeArgs(new Object[] {List.of("a", "b")}, ConduitLocaleResolver.ZH_CN))
                .containsExactly("a、b");
        assertThat(ErrorMessages.normalizeArgs(new Object[] {List.of("a", "b")}, ConduitLocaleResolver.EN))
                .containsExactly("a, b");
        assertThat(ErrorMessages.normalizeArgs(null, ConduitLocaleResolver.EN)).isEmpty();
    }

    private static Set<Integer> placeholders(String v) {
        Set<Integer> out = new TreeSet<>();
        Matcher m = PLACEHOLDER.matcher(v);
        while (m.find()) {
            out.add(Integer.parseInt(m.group(1)));
        }
        return out;
    }
}
