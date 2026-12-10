package dev.conduit.common.bus;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;

/**
 * 消息总线配置（前缀 conduit.bus）。
 *
 * @param streamKey  上行消息流的 Redis key
 * @param deadKey    死信流的 Redis key
 * @param maxLen     上行流的近似最大长度（超出后旧消息被裁剪）
 * @param deadMaxLen 死信流的近似最大长度
 * @param replicaAcks 写入后要求至少多少个 Redis 从库确认（WAIT）；0 表示不等待，与旧行为一致。
 *                    分布式部署（Redis 一主多从）下设为 1，确认不足按写失败处理，transport 不回 PUBACK
 * @param replicaAckTimeout WAIT 的最长等待时间
 * @param initialStreams 首次初始化布局时的上行流条数 S（1..1024 的 2 的幂，默认 16）
 * @param sealGrace  布局切换后旧 epoch 封口前的最短等待（覆盖停顿实例的在途写入）
 * @param prevRetention 旧 epoch 封口且入库确认完毕后的保留时长（供遥测重放），之后删除旧流
 */
@ConfigurationProperties(prefix = "conduit.bus")
public record MessageBusProperties(
        @DefaultValue("conduit:stream:up") String streamKey,
        @DefaultValue("conduit:stream:dead") String deadKey,
        @DefaultValue("1000000") long maxLen,
        @DefaultValue("100000") long deadMaxLen,
        @DefaultValue("0") int replicaAcks,
        @DefaultValue("1s") Duration replicaAckTimeout,
        @DefaultValue("16") int initialStreams,
        @DefaultValue("30s") Duration sealGrace,
        @DefaultValue("24h") Duration prevRetention) {

    /**
     * 兼容旧调用点的六参数构造：布局参数取默认值（16 条流、封口等待 30 秒、旧流保留 24 小时）。
     */
    public MessageBusProperties(String streamKey, String deadKey, long maxLen, long deadMaxLen,
                                int replicaAcks, Duration replicaAckTimeout) {
        this(streamKey, deadKey, maxLen, deadMaxLen, replicaAcks, replicaAckTimeout,
                16, Duration.ofSeconds(30), Duration.ofHours(24));
    }

    /**
     * 绑定时校验复制确认参数，配错即启动失败：确认数为负没有意义；等待时间为 0 时 WAIT 会无限阻塞（Redis 语义），
     * 为负或缺失同样不合法。
     */
    @ConstructorBinding
    public MessageBusProperties {
        if (replicaAcks < 0) {
            throw new IllegalArgumentException("conduit.bus.replica-acks 不能为负数（实际 " + replicaAcks + "）");
        }
        if (replicaAckTimeout == null || replicaAckTimeout.isNegative() || replicaAckTimeout.isZero()) {
            throw new IllegalArgumentException("conduit.bus.replica-ack-timeout 必须为正数（实际 " + replicaAckTimeout + "）");
        }
        if (!BusSlots.validStreamCount(initialStreams)) {
            throw new IllegalArgumentException("conduit.bus.initial-streams 必须是 1..1024 的 2 的幂（实际 " + initialStreams + "）");
        }
        if (sealGrace == null || sealGrace.isNegative() || sealGrace.isZero()) {
            throw new IllegalArgumentException("conduit.bus.seal-grace 必须为正数（实际 " + sealGrace + "）");
        }
        if (prevRetention == null || prevRetention.isNegative()) {
            throw new IllegalArgumentException("conduit.bus.prev-retention 不能为负数（实际 " + prevRetention + "）");
        }
    }
}
