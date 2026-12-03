package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

/**
 * 模拟设备对设备影子文档的响应逻辑（不含 MQTT）。平台下发完整期望文档
 * {@code {version, desired:{标识:值}, ts}}，设备按版本规则整份原子应用：
 * <ul>
 *   <li>版本不大于已响应的最后版本：不重新应用，原样重发最后一次响应（确认或拒绝）；</li>
 *   <li>有属性取值不合法（目前：{@code powerLimit} 小于 10，演示设备最小限值）：整份不应用，回拒绝 code=3；</li>
 *   <li>否则应用 valve / powerLimit / alarmThreshold 到 {@link DeviceOverrides} 并回确认 code=0。文档里没有的属性保持当前值。</li>
 * </ul>
 * 已响应版本只存内存，重启后从 0 起，设备上线先发 {@link #getRequest()}，平台补发后重新应用。
 * 一个实例对应一台设备，线程安全由 synchronized 保证。
 */
public final class ShadowResponder {

    private static final Logger log = LoggerFactory.getLogger(ShadowResponder.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 演示设备的有功限值下限（%）。 */
    static final int MIN_POWER_LIMIT = 10;
    private static final int CODE_REJECTED = 3;

    private final Random random;
    private long lastVersion;
    private byte[] lastResponse;

    public ShadowResponder(Random random) {
        this.random = random;
    }

    /** 设备上线（含重连）后发到 up/shadow 的请求：{@code {"method":"get"}}，请平台补发当前期望文档。 */
    public static byte[] getRequest() {
        return "{\"method\":\"get\"}".getBytes(StandardCharsets.UTF_8);
    }

    /** 回复前的随机延迟（毫秒，200～800），模拟设备执行耗时。 */
    public long replyDelayMillis() {
        return 200 + random.nextInt(601);
    }

    /** 已响应（应用或拒绝）的最后版本，未响应过为 0。 */
    public synchronized long lastVersion() {
        return lastVersion;
    }

    /**
     * 处理一份下发的影子文档。
     *
     * @param payload 下发载荷
     * @param state   本设备的可变状态，应用期望值会修改它
     * @return 要发到 up/shadow 的响应；载荷非法（无整数 version 或 desired 非对象）时为空，不改变任何状态
     */
    public synchronized Optional<byte[]> handle(byte[] payload, DeviceOverrides state) {
        JsonNode root;
        try {
            root = JSON.readTree(payload);
        } catch (IOException | RuntimeException e) {
            log.debug("Ignoring unparseable shadow payload");
            return Optional.empty();
        }
        if (root == null || !root.path("version").isIntegralNumber() || !root.path("desired").isObject()) {
            log.debug("Ignoring shadow payload without a valid version or desired");
            return Optional.empty();
        }
        long version = root.get("version").asLong();
        if (version <= lastVersion) {
            return Optional.ofNullable(lastResponse);
        }
        JsonNode desired = root.get("desired");
        byte[] response = rejection(version, desired);
        if (response == null) {
            apply(desired, state);
            response = ack(version);
        }
        lastVersion = version;
        lastResponse = response;
        return Optional.of(response);
    }

    /** 校验整份文档，有不合格属性返回拒绝响应，全部合格返回 null。 */
    private static byte[] rejection(long version, JsonNode desired) {
        for (Iterator<Map.Entry<String, JsonNode>> it = desired.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            String key = e.getKey();
            if (key.equals("valve") || key.equals("powerLimit") || key.equals("alarmThreshold")) {
                if (!e.getValue().isNumber() && !e.getValue().isBoolean()) {
                    return reject(version, "取值类型不合法", key);
                }
            }
            if (key.equals("powerLimit") && e.getValue().asDouble() < MIN_POWER_LIMIT) {
                return reject(version, "低于设备最小限值", "powerLimit");
            }
        }
        return null;
    }

    /** 应用已校验的文档；只处理本设备认识的属性。 */
    private static void apply(JsonNode desired, DeviceOverrides state) {
        JsonNode valve = desired.get("valve");
        if (valve != null) {
            state.setValveOpen(valve.isBoolean() ? valve.asBoolean() : valve.asDouble() != 0);
        }
        JsonNode power = desired.get("powerLimit");
        if (power != null) {
            state.setPowerLimitPercent((int) Math.max(0, Math.min(100, Math.round(power.asDouble()))));
        }
        JsonNode threshold = desired.get("alarmThreshold");
        if (threshold != null) {
            state.setAlarmThreshold(Math.round(threshold.asDouble() * 10) / 10.0);
        }
    }

    private static byte[] ack(long version) {
        ObjectNode out = JSON.createObjectNode().put("method", "ack").put("version", version).put("code", 0);
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] reject(long version, String message, String property) {
        ObjectNode out = JSON.createObjectNode().put("method", "ack").put("version", version)
                .put("code", CODE_REJECTED).put("message", message).put("property", property);
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }
}
