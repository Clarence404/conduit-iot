package dev.conduit.common.bus;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 总线布局的存储接口（当前实现为 Redis）。所有改变布局的操作都是原子的，多个 server / transport 实例并发调用安全。
 */
public interface BusLayoutStore {

    /** 读取当前布局；未初始化时为空。 */
    Optional<BusLayout> read();

    /**
     * 键不存在才写入初始布局 {@code epoch=1}（原子），返回最终布局（并发时各方得到同一份）。
     *
     * @param streams   初始流条数 S
     * @param upgrading 是否从旧单流升级：true 时同时写 {@code prevEpoch=0, prevStreams=1}
     */
    BusLayout initIfAbsent(int streams, boolean upgrading);

    /**
     * 切换到新的流条数（只能翻倍），原子校验并写入 {@code epoch+1}。
     *
     * @param newStreams 新 S，须为当前 S 的 2 倍
     * @return 新布局
     * @throws LayoutConflictException 切换进行中（{@code LAYOUT_SWITCH_IN_PROGRESS}）或不是 2 倍（{@code INVALID_STREAM_COUNT}）
     */
    BusLayout switchTo(int newStreams);

    /**
     * 记录某 transport 实例已切到指定 epoch 且按旧布局开始的调用都已返回（集合带 7 天 TTL，每次调用都原子地续满）。
     * transport 在切换未封口期间每次刷新都重复调用，切换窗口再长也不会因 TTL 过期而丢掉报告。
     */
    void markSwitched(long epoch, String instanceId);

    /** 已切到指定 epoch 的 transport 实例 id。 */
    Set<String> switchedMembers(long epoch);

    /** 存活的 transport 实例：成员 zset 中分值不早于 Redis 当前时间 15 秒的成员。 */
    List<String> liveTransportMembers();

    /** 旧 epoch 的封口时刻（Redis 毫秒）；未封口为空。 */
    Optional<Long> sealedAt(long prevEpoch);

    /** 封口旧 epoch（幂等，重复调用不改变首次时刻）。 */
    void seal(long prevEpoch);

    /** 清除上一布局字段，仅当 {@code prevEpoch} 仍为期望值时生效。 */
    void clearPrev(long expectedPrevEpoch);

    /** Redis 服务端当前时间（毫秒）。 */
    long redisTimeMillis();

    /** 指定键是否存在。 */
    boolean exists(String key);
}
