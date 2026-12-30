package dev.conduit.server.collector;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/**
 * 采集程序最近一次的报告与进行中的试读，存 Redis（V1.1-B）：都是可以丢的，采集程序每分钟重报一次。
 * deviceKey 由调用方从受租户过滤的查询或可信身份取得。
 */
@Component
public class CollectorStore {

    private static final Duration STATUS_TTL = Duration.ofDays(7);
    static final Duration READ_TTL = Duration.ofMinutes(5);
    private static final String PENDING = "{}";

    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public CollectorStore(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    private static String statusKey(String gatewayKey) {
        return "conduit:collector:status:" + gatewayKey;
    }

    private static String readKey(String gatewayKey, String id) {
        return "conduit:collector:read:" + gatewayKey + ":" + id;
    }

    /** 保存一次报告，记下平台收到的时刻。 */
    void saveStatus(String gatewayKey, JsonNode body, long now) {
        redis.opsForValue().set(statusKey(gatewayKey), text(((ObjectNode) body).put("receivedAt", now)), STATUS_TTL);
    }

    Optional<JsonNode> status(String gatewayKey) {
        return Optional.ofNullable(redis.opsForValue().get(statusKey(gatewayKey))).map(this::tree);
    }

    /** 登记一次试读；没有登记过的结果不收。 */
    void startRead(String gatewayKey, String id) {
        redis.opsForValue().set(readKey(gatewayKey, id), PENDING, READ_TTL);
    }

    /** 保存试读结果；不是本网关登记过的 id 直接忽略。 */
    void finishRead(String gatewayKey, String id, JsonNode body) {
        redis.opsForValue().setIfPresent(readKey(gatewayKey, id), text(body), READ_TTL);
    }

    /** 试读的内容：空对象为还没有结果；没有登记或已过期为空。 */
    Optional<JsonNode> read(String gatewayKey, String id) {
        return Optional.ofNullable(redis.opsForValue().get(readKey(gatewayKey, id))).map(this::tree);
    }

    private JsonNode tree(String text) {
        try {
            return json.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String text(JsonNode node) {
        try {
            return json.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
