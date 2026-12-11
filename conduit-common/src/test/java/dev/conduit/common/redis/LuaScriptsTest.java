package dev.conduit.common.redis;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scripting.support.StaticScriptSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link LuaScripts} 的单元测试：脚本内容与 SHA1 与 classpath 资源一致，且脚本源为静态文本
 * （若为资源源，每次 getSha1 都会去 jar 里检查修改时间，曾占 server 23% 的 CPU 采样）。
 */
class LuaScriptsTest {

    @Test
    void loadsScriptTextAndSha1FromClasspath() throws Exception {
        String expected = new ClassPathResource("redis/bus-layout-init.lua").getContentAsString(StandardCharsets.UTF_8);

        RedisScript<Long> script = LuaScripts.load("redis/bus-layout-init.lua", Long.class);

        assertThat(script.getScriptAsString()).isEqualTo(expected);
        assertThat(script.getResultType()).isEqualTo(Long.class);
        String sha1 = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-1").digest(expected.getBytes(StandardCharsets.UTF_8)));
        assertThat(script.getSha1()).isEqualTo(sha1);
    }

    @Test
    void scriptSourceIsStaticSoSha1NeverRereadsTheJar() {
        RedisScript<Long> script = LuaScripts.load("redis/bus-layout-switch.lua", Long.class);

        assertThat(ReflectionTestUtils.getField(script, "scriptSource")).isInstanceOf(StaticScriptSource.class);
    }

    @Test
    void missingResourceFailsFast() {
        assertThatThrownBy(() -> LuaScripts.load("redis/no-such.lua", Long.class))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("redis/no-such.lua");
    }
}
