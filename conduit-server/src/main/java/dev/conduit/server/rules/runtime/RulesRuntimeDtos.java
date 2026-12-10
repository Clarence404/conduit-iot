package dev.conduit.server.rules.runtime;

import java.util.List;

/**
 * 规则运行时平台接口的数据传输对象（时间一律为毫秒时间戳）。
 */
public final class RulesRuntimeDtos {

    private RulesRuntimeDtos() {
    }

    /**
     * 总线布局与切换状态。
     *
     * @param epoch            当前 epoch
     * @param streams          当前流条数 S
     * @param prevEpoch        切换中的上一 epoch；没有为 null
     * @param prevStreams      上一布局的流条数；没有为 null
     * @param switchedAt       切换时刻（Redis 服务端毫秒）
     * @param sealedAt         上一 epoch 的封口时刻；没有上一 epoch 或未封口为 null
     * @param prevDeleteAfter  旧流最早可删除的时刻（封口 + prev-retention）；未封口为 null
     * @param lateEpochEntries 本实例自启动以来记录的迟到条目数（实例内计数）
     */
    public record LayoutView(long epoch, int streams, Long prevEpoch, Integer prevStreams, long switchedAt,
                             Long sealedAt, Long prevDeleteAfter, long lateEpochEntries) {
    }

    /**
     * 一条流的状态（来自租约与存档表，任一实例都能回答）。没有持有者时 owner 为 null；还没有存档时
     * lagMs / windowMs / lagRatio / checkpointAt / stateBytes 为 null。
     *
     * @param lagMs        积压毫秒：流尾条目 id 的毫秒 − 已应用位置的毫秒（读到流尾为 0），为最近一次存档时的测量值
     * @param windowMs     保留窗口毫秒：Redis 当前毫秒 − 流首条目 id 的毫秒
     * @param lagRatio     积压比例 = lagMs / windowMs（窗口为 0 时为 0）
     * @param checkpointAt 最近一次存档时刻
     * @param slots        本流负责的槽中已有状态行的槽数
     * @param stateBytes   本流状态的压缩字节数（最近一次存档）
     */
    public record StreamView(long epoch, int index, String owner, Long lagMs, Long windowMs, Double lagRatio,
                             Long checkpointAt, int slots, Long stateBytes) {
    }

    /** 存活的运行时实例：最近心跳时刻与当前持有的流数。 */
    public record InstanceView(String instanceId, long heartbeatAt, int heldStreams) {
    }

    /** 状态总览；布局尚未初始化时 layout 为 null、streams 为空。 */
    public record StatusView(LayoutView layout, List<StreamView> streams, List<InstanceView> instances) {
    }

    /** 扩容请求：目标流条数（只接受当前 S 的 2 倍）。 */
    public record ScaleRequest(Integer streams) {
    }

    /** 设备自检计数（取自存档，最多落后一个存档间隔）。 */
    public record CounterResponse(String deviceKey, long messages, long rawProperties, long dedupProperties,
                                  Long maxTs, long connects, long disconnects, long updatedAt) {
    }
}
