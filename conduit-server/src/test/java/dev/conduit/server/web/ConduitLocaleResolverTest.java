package dev.conduit.server.web;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link ConduitLocaleResolver}：只看首选语言的主语言是否为 en，其余（含缺失与乱写）一律 zh-CN。 */
class ConduitLocaleResolverTest {

    private final ConduitLocaleResolver resolver = new ConduitLocaleResolver();

    private Locale resolve(String header) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (header != null) {
            request.addHeader("Accept-Language", header);
        }
        return resolver.resolveLocale(request);
    }

    @Test
    void missingHeaderIsChinese() {
        assertThat(resolve(null)).isEqualTo(ConduitLocaleResolver.ZH_CN);
        assertThat(resolve("")).isEqualTo(ConduitLocaleResolver.ZH_CN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"zh-CN", "zh-TW", "fr", "xx-!!", "zh-CN,en;q=0.9", "*"})
    void nonEnglishIsChinese(String header) {
        assertThat(resolve(header)).isEqualTo(ConduitLocaleResolver.ZH_CN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"en", "en-US", "en-GB,zh;q=0.5", "EN-us", "fr;q=0.1,en-GB;q=0.8"})
    void englishFirst(String header) {
        assertThat(resolve(header)).isEqualTo(ConduitLocaleResolver.EN);
    }

    @Test
    void setLocaleUnsupported() {
        assertThatThrownBy(() -> resolver.setLocale(new MockHttpServletRequest(), new MockHttpServletResponse(),
                Locale.ENGLISH)).isInstanceOf(UnsupportedOperationException.class);
    }
}
