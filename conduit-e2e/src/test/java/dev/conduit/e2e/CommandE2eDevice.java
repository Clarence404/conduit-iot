package dev.conduit.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import dev.conduit.simulator.DeviceCredentials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试代码扮演的、会响应平台指令的设备：以 QoS1 订阅 {@code down/service}，收到指令后按 id 去重计执行次数
 * （同一 id 只在第一次计数），并总是以 QoS1 向 {@code up/reply} 回 {@code code=0} 的回执；
 * 重复收到同一指令（transport 宕机后由别的实例重发）时只重发回执、不重复执行。
 */
final class CommandE2eDevice implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CommandE2eDevice.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DeviceCredentials credentials;
    private final Mqtt5AsyncClient client;
    private final Map<String, AtomicInteger> executions = new ConcurrentHashMap<>();
    private final AtomicInteger duplicates = new AtomicInteger();

    CommandE2eDevice(String host, int port, DeviceCredentials credentials) {
        this.credentials = credentials;
        this.client = MqttClient.builder().useMqttVersion5()
                .identifier(credentials.deviceKey())
                .serverHost(host).serverPort(port)
                .simpleAuth().username(credentials.deviceKey())
                .password(credentials.secret().getBytes(StandardCharsets.UTF_8))
                .applySimpleAuth()
                .buildAsync();
    }

    /** 连接并订阅指令主题；订阅获批后才返回，因此返回即表示可以接收指令。 */
    void connect() throws Exception {
        client.connect().get(10, TimeUnit.SECONDS);
        String topic = "conduit/" + credentials.productKey() + "/" + credentials.deviceKey() + "/down/service";
        client.subscribeWith().topicFilter(topic).qos(MqttQos.AT_LEAST_ONCE).callback(this::onCommand)
                .send().get(10, TimeUnit.SECONDS);
    }

    /** 处理一条下行指令：首次出现的 id 计一次执行，重复的只计入重复数；无论是否重复都回执成功。 */
    private void onCommand(Mqtt5Publish publish) {
        try {
            JsonNode command = MAPPER.readTree(publish.getPayloadAsBytes());
            String id = command.path("id").asText("");
            if (id.isEmpty()) {
                log.warn("Command without id ignored: device {}", credentials.deviceKey());
                return;
            }
            if (executions.putIfAbsent(id, new AtomicInteger(1)) != null) {
                // 重复投递不算再执行一次，只重发回执
                duplicates.incrementAndGet();
                log.info("Device {} received duplicate command {}", credentials.deviceKey(), id);
            }
            String reply = MAPPER.writeValueAsString(Map.of("id", id, "code", 0, "message", "ok"));
            client.publishWith()
                    .topic("conduit/" + credentials.productKey() + "/" + credentials.deviceKey() + "/up/reply")
                    .qos(MqttQos.AT_LEAST_ONCE).payload(reply.getBytes(StandardCharsets.UTF_8)).send()
                    .whenComplete((result, error) -> {
                        if (error != null) {
                            log.warn("Device {} reply publish for {} failed", credentials.deviceKey(), id, error);
                        }
                    });
        } catch (Exception e) {
            log.warn("Device {} failed to handle a command", credentials.deviceKey(), e);
        }
    }

    /** 各指令 id 的执行次数快照（去重后，正常恒为 1）。 */
    Map<String, Integer> executions() {
        Map<String, Integer> snapshot = new HashMap<>();
        executions.forEach((id, n) -> snapshot.put(id, n.get()));
        return snapshot;
    }

    /** 收到的重复指令总数（同一 id 第二次及以后到达）。 */
    int duplicatesReceived() {
        return duplicates.get();
    }

    @Override
    public void close() {
        try {
            client.disconnect().get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.trace("Disconnect of {} failed: {}", credentials.deviceKey(), e.toString());
        }
    }
}
