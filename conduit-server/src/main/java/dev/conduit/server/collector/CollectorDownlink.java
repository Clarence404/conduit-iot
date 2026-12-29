package dev.conduit.server.collector;

import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.command.CommandIds;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** 往下行流写发给采集程序的报文（{@code down/collector}，V1.1-B）。写流失败时抛出，由调用方决定要不要紧。 */
@Component
public class CollectorDownlink {

    static final String TOPIC = "down/collector";
    /** 采集程序不在线时不必久留：它连上后会自己来取。 */
    private static final Duration TTL = Duration.ofSeconds(60);
    private static final String CHANGED = "{\"method\":\"changed\"}";

    private final DownlinkBus downlink;

    public CollectorDownlink(DownlinkBus downlink) {
        this.downlink = downlink;
    }

    /** 发一条报文。 */
    public void send(String productKey, String deviceKey, String payload) {
        downlink.publish(new DownlinkCommand("m-" + CommandIds.next().substring(CommandIds.PREFIX.length()), productKey,
                deviceKey, TOPIC, payload, System.currentTimeMillis() + TTL.toMillis(), DownlinkCommand.Kind.COLLECTOR));
    }

    /** 告诉采集程序配置变了，它会马上来取。 */
    public void changed(String productKey, String deviceKey) {
        send(productKey, deviceKey, CHANGED);
    }
}
