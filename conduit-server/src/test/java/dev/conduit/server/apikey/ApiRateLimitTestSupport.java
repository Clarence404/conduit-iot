package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.support.IntegrationTestBase;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API 密钥限流集成测试的公共辅助：建密钥、按 Redis 时钟对齐到一秒开头连发请求。 */
abstract class ApiRateLimitTestSupport extends IntegrationTestBase {

    @Autowired
    ObjectMapper json;

    /** 新建的密钥：库 id、keyId 与完整文本。 */
    record Key(long id, String keyId, String token) {
    }

    Key createKey(String jwt, String access, int rateLimit) throws Exception {
        String body = mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"%s\",\"access\":\"%s\",\"rateLimit\":%d}"
                                .formatted(unique("k"), access, rateLimit)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode v = json.readTree(body);
        return new Key(v.path("key").path("id").asLong(), v.path("key").path("keyId").asText(), v.path("token").asText());
    }

    MockHttpServletResponse devices(Key key) throws Exception {
        return mvc.perform(get("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, "Bearer " + key.token()))
                .andReturn().getResponse();
    }

    /** Redis 服务端时钟（毫秒）：限流窗口按它划分。 */
    long redisMillis() {
        Long now = redis.execute((RedisCallback<Long>) c -> c.serverCommands().time());
        return now == null ? 0 : now;
    }

    /** 一次落在同一个自然秒内的连发：秒值与各次响应。 */
    record Burst(long second, List<MockHttpServletResponse> responses) {
    }

    /** 等到 Redis 新一秒的前 100 毫秒再依次发请求；万一跨秒则整批重来。 */
    Burst burst(int count, Key... keys) throws Exception {
        for (int attempt = 0; attempt < 5; attempt++) {
            long now = redisMillis();
            while (now % 1000 >= 100) {
                Thread.sleep(10);
                now = redisMillis();
            }
            List<MockHttpServletResponse> responses = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                responses.add(devices(keys[i % keys.length]));
            }
            if (redisMillis() / 1000 == now / 1000) {
                return new Burst(now / 1000, responses);
            }
        }
        throw new AssertionError("连发 " + count + " 个请求始终跨秒");
    }
}
