package dev.conduit.common.bus;

import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.RawMessageCodec;

import java.util.Map;
import java.util.Objects;

/**
 * 从总线取到的一次投递。保留原始字段，便于 envelope 损坏时仍能整条送进死信。
 *
 * @param stream        条目所在的流键（按布局分流后确认、死信都要知道它在哪条流）
 * @param id            流条目 id
 * @param fields        原始字段
 * @param deliveryCount 投递次数，语义见 {@link MessageBus}
 */
public record Delivery(String stream, String id, Map<String, String> fields, long deliveryCount) {

    /** 流键与 id 必填；字段做不可变拷贝。 */
    public Delivery {
        Objects.requireNonNull(stream, "stream");
        Objects.requireNonNull(id, "id");
        fields = Map.copyOf(fields);
    }

    /**
     * 解码 envelope。deliveryCount 语义见 {@link MessageBus}。
     *
     * @throws IllegalArgumentException envelope 字段缺失或非法（调用方应据此送入死信）
     */
    public RawMessage message() {
        return RawMessageCodec.fromFields(fields);
    }
}
