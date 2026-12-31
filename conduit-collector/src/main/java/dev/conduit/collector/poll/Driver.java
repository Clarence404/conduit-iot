package dev.conduit.collector.poll;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.collector.config.CollectorConfig;

import java.util.function.Consumer;

/** 一种采集方式（V1.1-C）：按配置轮询自己那一类设备，并执行平台发来的请求。 */
public interface Driver extends AutoCloseable {

    /** 停掉现有的轮询，按新配置重新开始。 */
    void apply(CollectorConfig config, EndpointPoller.Listener listener);

    /**
     * 执行平台的请求（试读、浏览等），不阻塞调用线程。
     *
     * @param reply 接收结果，可能在别的线程上调用
     * @return 不认识这种请求时为 false
     */
    boolean request(JsonNode request, Consumer<ObjectNode> reply);

    /** 把自己的运行情况写进报告；没有可说的就不写。 */
    default void report(ObjectNode body) {
    }

    @Override
    void close();
}
