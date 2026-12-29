package dev.conduit.transport.monitor;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.common.device.DeviceKeyRules;
import dev.conduit.common.presence.ConnectedDevices;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * 每 {@link #INTERVAL} 向 EMQX 取一次「此刻连着哪些设备」，写入 {@link ConnectedDevices} 供 server 核对在线状态（V0.8-D）。
 * 只由持有 0 号身份的实例执行，多个实例不会重复取。
 *
 * <p>宁可少核对一轮，也不写不完整的名单：任何一页失败，或集群里有节点不在运行（它上面的设备不会出现在结果里），
 * 这一轮就放弃。
 */
public class ConnectedDevicesSampler {

    /** 取名单的间隔。 */
    public static final Duration INTERVAL = Duration.ofMinutes(5);
    /** 每页条数，EMQX 允许的最大值。 */
    static final int PAGE_SIZE = 10_000;
    private static final Logger log = LoggerFactory.getLogger(ConnectedDevicesSampler.class);

    private final RestClient client;
    private final ConnectedDevices store;
    private final BooleanSupplier responsible;
    private final Clock clock;
    private boolean failing;

    /**
     * @param client      EMQX 管理接口（{@link EmqxRest#client}）
     * @param responsible 本实例此刻是否负责（持有 0 号身份）
     */
    public ConnectedDevicesSampler(RestClient client, ConnectedDevices store, BooleanSupplier responsible, Clock clock) {
        this.client = client;
        this.store = store;
        this.responsible = responsible;
        this.clock = clock;
    }

    /** 执行一轮；任何错误只记日志（首次 WARN，之后 DEBUG），不抛出，否则定时器会永久停掉。 */
    public void run() {
        if (!responsible.getAsBoolean()) {
            return;
        }
        try {
            long startedAt = clock.millis();
            requireAllNodesRunning();
            List<String> keys = connectedDevices();
            boolean stored = store.publish(startedAt, keys, INTERVAL.dividedBy(2));
            failing = false;
            log.debug("Sampled {} connected device(s), stored={}", keys.size(), stored);
        } catch (Throwable t) {
            if (failing) {
                log.debug("Sampling connected devices failed again: {}", t.toString());
            } else {
                failing = true;
                log.warn("Sampling connected devices failed, presence is not reconciled until it recovers: {}", t.toString());
            }
        }
    }

    private void requireAllNodesRunning() {
        JsonNode nodes = client.get().uri("/api/v5/nodes").retrieve().body(JsonNode.class);
        if (nodes == null || !nodes.isArray() || nodes.isEmpty()) {
            throw new IllegalStateException("EMQX returned no nodes");
        }
        for (JsonNode n : nodes) {
            if (!"running".equals(n.path("node_status").asText())) {
                throw new IllegalStateException("EMQX node " + n.path("node").asText() + " is not running");
            }
        }
    }

    /** 逐页取全部连接的 clientId，去掉平台自己的连接（conduit 开头）。 */
    private List<String> connectedDevices() {
        List<String> keys = new ArrayList<>();
        for (int page = 1; ; page++) {
            JsonNode body = client.get()
                    .uri("/api/v5/clients?conn_state=connected&fields=clientid&limit={l}&page={p}", PAGE_SIZE, page)
                    .retrieve().body(JsonNode.class);
            if (body == null || !body.path("data").isArray() || !body.path("meta").has("hasnext")) {
                throw new IllegalStateException("Unexpected EMQX client list on page " + page);
            }
            for (JsonNode c : body.path("data")) {
                String id = c.path("clientid").asText();
                if (!id.isEmpty() && !id.toLowerCase(Locale.ROOT).startsWith(DeviceKeyRules.RESERVED_PREFIX)) {
                    keys.add(id);
                }
            }
            if (!body.path("meta").path("hasnext").asBoolean()) {
                return keys;
            }
        }
    }
}
