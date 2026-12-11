package dev.conduit.common.bus;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 上行总线的布局版本：当前 epoch 与流条数 S，以及切换中的上一个布局。
 * <p>
 * 流键带 epoch（{@code conduit:stream:up:e{epoch}:{i}}），同一 epoch 的流只按同一个 S 写入，
 * 切换时新旧流不混写。旧的单流 {@link #LEGACY_KEY} 视为 epoch 0、S = 1。
 *
 * @param epoch       当前 epoch（正整数）
 * @param streams     当前流条数 S（1..1024 的 2 的幂）
 * @param prevEpoch   切换中的上一 epoch；没有则为 null（0 表示旧单流）
 * @param prevStreams 上一布局的流条数；与 prevEpoch 同空同不空
 * @param switchedAt  切换时刻（Redis 服务端毫秒）
 */
public record BusLayout(long epoch, int streams, Long prevEpoch, Integer prevStreams, long switchedAt) {

    /** 旧单流的键，即 epoch 0 的唯一一条流。 */
    public static final String LEGACY_KEY = "conduit:stream:up";

    private static final String PREFIX = "conduit:stream:up:e";

    /** 校验：S 合法、epoch 为正、prevEpoch 与 prevStreams 同时有或没有且 prevStreams 合法。 */
    public BusLayout {
        if (epoch < 1) {
            throw new IllegalArgumentException("epoch 必须为正（实际 " + epoch + "）");
        }
        if (!BusSlots.validStreamCount(streams)) {
            throw new IllegalArgumentException("流条数不合法：" + streams);
        }
        if ((prevEpoch == null) != (prevStreams == null)) {
            throw new IllegalArgumentException("prevEpoch 与 prevStreams 必须同时存在或同时缺省");
        }
        if (prevStreams != null && !BusSlots.validStreamCount(prevStreams)) {
            throw new IllegalArgumentException("上一布局流条数不合法：" + prevStreams);
        }
    }

    /**
     * 指定 epoch 的第 i 条流的键；epoch 0 只有旧单流。
     */
    public static String key(long epoch, int i) {
        return epoch == 0 ? LEGACY_KEY : PREFIX + epoch + ":" + i;
    }

    /** 当前布局第 i 条流的键。 */
    public String streamKey(int i) {
        return key(epoch, i);
    }

    /** 上一布局第 i 条流的键（prevEpoch 为 0 时返回旧单流键）；没有上一布局时抛异常。 */
    public String prevStreamKey(int i) {
        if (prevEpoch == null) {
            throw new IllegalStateException("没有上一布局");
        }
        return key(prevEpoch, i);
    }

    /** 当前布局的全部流键，按序号排列。 */
    public List<String> currentKeys() {
        List<String> keys = new ArrayList<>(streams);
        for (int i = 0; i < streams; i++) {
            keys.add(streamKey(i));
        }
        return keys;
    }

    /** 上一布局的全部流键；没有上一布局时为空列表。 */
    public List<String> prevKeys() {
        if (prevEpoch == null) {
            return List.of();
        }
        List<String> keys = new ArrayList<>(prevStreams);
        for (int i = 0; i < prevStreams; i++) {
            keys.add(prevStreamKey(i));
        }
        return keys;
    }

    /** 设备所在的当前流键：设备 → 槽 → 流。 */
    public String keyFor(String deviceKey) {
        return streamKey(BusSlots.streamOf(BusSlots.slotOf(deviceKey), streams));
    }

    /**
     * 从 Redis hash 解析布局。
     *
     * @param fields hash 全部字段；空表示未初始化
     * @return 布局；fields 为空返回 null
     * @throws IllegalArgumentException 字段缺失或不合法
     */
    static BusLayout parse(Map<?, ?> fields) {
        if (fields == null || fields.isEmpty()) {
            return null;
        }
        Object pe = fields.get("prevEpoch");
        Object ps = fields.get("prevStreams");
        return new BusLayout(
                Long.parseLong(String.valueOf(fields.get("epoch"))),
                Integer.parseInt(String.valueOf(fields.get("streams"))),
                pe == null ? null : Long.parseLong(String.valueOf(pe)),
                ps == null ? null : Integer.parseInt(String.valueOf(ps)),
                Long.parseLong(String.valueOf(fields.get("switchedAt") == null ? "0" : fields.get("switchedAt"))));
    }
}
