package dev.conduit.server.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 判断「内容一样」用的规范文本：字段顺序、null 与数字写法不影响，值与数组顺序影响。 */
class CanonicalJsonTest {

    private static String canonical(String text) throws Exception {
        return ConfigImporter.canonical(new ObjectMapper().readTree(text));
    }

    @Test
    void ignoresSpelling() throws Exception {
        assertThat(canonical("{\"a\":50.0,\"b\":null,\"c\":[0.0,100]}")).isEqualTo(canonical("{\"c\":[0,1e2],\"a\":50}"));
        assertThat(canonical("{\"a\":0}")).isEqualTo(canonical("{\"a\":-0.0}"));
        assertThat(canonical("[1e999999]")).hasSizeLessThan(30);
    }

    @Test
    void keepsDifferences() throws Exception {
        assertThat(canonical("{\"a\":50}")).isNotEqualTo(canonical("{\"a\":\"50\"}"));
        assertThat(canonical("[1,2]")).isNotEqualTo(canonical("[2,1]"));
        assertThat(canonical("[12]")).isNotEqualTo(canonical("[1,2]"));
        assertThat(canonical("{\"a\":\"\"}")).isNotEqualTo(canonical("{}"));
    }
}
