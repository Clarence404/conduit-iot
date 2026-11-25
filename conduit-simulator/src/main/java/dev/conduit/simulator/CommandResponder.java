package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

/**
 * 模拟设备对平台指令的响应逻辑（不含 MQTT）：解析下发载荷，按服务修改 {@link DeviceOverrides} 并生成回执载荷。
 * 同一 id 只执行一次，重复收到时重发缓存的回执（最近 1000 条，LRU），模拟设备侧的幂等。
 * 一个实例对应一台设备，线程安全由 synchronized 保证。
 */
public final class CommandResponder {

    private static final Logger log = LoggerFactory.getLogger(CommandResponder.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int CACHE_SIZE = 1000;

    private final Clock clock;
    private final Random random;
    /** id 到回执；诊断类不回执的指令也记入，值为 null，重复收到时同样不回执。 */
    private final Map<String, byte[]> handled = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return size() > CACHE_SIZE;
        }
    };

    public CommandResponder(Clock clock, Random random) {
        this.clock = clock;
        this.random = random;
    }

    /** 回执前的随机延迟（毫秒，200～800），模拟设备执行耗时。 */
    public long replyDelayMillis() {
        return 200 + random.nextInt(601);
    }

    /**
     * 处理一条下发指令。
     *
     * @param productName 产品名称（目前行为统一，保留以便按产品区分）
     * @param payload     下发载荷 {@code {id, service, params, ts, expiresAt}}
     * @param state       本设备的可变状态，开关阀、有功限值会改它
     * @return 回执载荷；不回执（载荷非法、diagnose）时为空。已处理过的 id 直接返回缓存的回执，不再改状态；
     *         已过 expiresAt 的指令不执行，回执 code=-1
     */
    public synchronized Optional<byte[]> handle(String productName, byte[] payload, DeviceOverrides state) {
        JsonNode root;
        try {
            root = JSON.readTree(payload);
        } catch (IOException | RuntimeException e) {
            log.debug("Ignoring unparseable command payload");
            return Optional.empty();
        }
        if (root == null || !root.isObject() || !root.path("id").isTextual() || root.path("id").asText().isEmpty()) {
            log.debug("Ignoring command payload without a valid id");
            return Optional.empty();
        }
        String id = root.get("id").asText();
        if (handled.containsKey(id)) {
            return Optional.ofNullable(handled.get(id));
        }
        byte[] reply = execute(root, state);
        handled.put(id, reply);
        return Optional.ofNullable(reply);
    }

    /** 按服务执行并生成回执；返回 null 表示不回执。 */
    private byte[] execute(JsonNode command, DeviceOverrides state) {
        String id = command.get("id").asText();
        JsonNode expiresAt = command.path("expiresAt");
        if (expiresAt.canConvertToLong() && clock.millis() > expiresAt.asLong()) {
            return reply(id, -1, "指令已过期，未执行", null);
        }
        String service = command.path("service").asText("");
        JsonNode params = command.path("params");
        switch (service) {
            case "setValve" -> {
                boolean open = params.path("open").asBoolean(true);
                state.setValveOpen(open);
                ObjectNode data = JSON.createObjectNode().put("valve", open ? "open" : "closed");
                return reply(id, 0, "ok", data);
            }
            case "setPowerLimit" -> {
                int percent = Math.max(0, Math.min(100, params.path("percent").asInt(100)));
                state.setPowerLimitPercent(percent);
                return reply(id, 0, "ok", JSON.createObjectNode().put("percent", percent));
            }
            case "selfTest" -> {
                return reply(id, 2, "自检未通过（演示）", null);
            }
            case "diagnose" -> {
                return null;
            }
            default -> {
                return reply(id, 0, "ok", null);
            }
        }
    }

    /** 组装回执载荷 {@code {id, code, message, data}}；data 为空时省略。 */
    private static byte[] reply(String id, int code, String message, ObjectNode data) {
        ObjectNode out = JSON.createObjectNode().put("id", id).put("code", code).put("message", message);
        if (data != null) {
            out.set("data", data);
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }
}
