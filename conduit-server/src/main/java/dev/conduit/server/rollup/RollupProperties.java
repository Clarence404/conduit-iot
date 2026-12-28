package dev.conduit.server.rollup;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 小时汇总配置（前缀 conduit.rollup）。取值非正时启动失败。
 *
 * @param enabled          是否使用汇总：关闭后不计算，查询全部走原始数据；补传登记照常，重新打开后结果仍然正确
 * @param executor         本实例是否参与计算（测试配置关闭，由测试直接调用）
 * @param poll             检查有没有要算的日子的间隔
 * @param grace            一天结束后等多久才算，让正常延迟的数据先入库
 * @param lateInterval     重算补传数据的间隔，攒一阵再算
 * @param pause            两次查询之间的停顿，避免计算时影响入库
 * @param columnsPerQuery  一次查询汇总几个测点
 * @param devicesPerQuery  一次查询最多几台设备，决定单次结果的大小
 * @param lateDevices      一次重算最多几台设备
 */
@ConfigurationProperties("conduit.rollup")
public record RollupProperties(@DefaultValue("true") boolean enabled,
                               @DefaultValue("true") boolean executor,
                               @DefaultValue("60s") Duration poll,
                               @DefaultValue("30m") Duration grace,
                               @DefaultValue("10m") Duration lateInterval,
                               @DefaultValue("50ms") Duration pause,
                               @DefaultValue("4") int columnsPerQuery,
                               @DefaultValue("5000") int devicesPerQuery,
                               @DefaultValue("200") int lateDevices) {

    public RollupProperties {
        if (poll.isNegative() || poll.isZero() || grace.isNegative() || lateInterval.isNegative() || pause.isNegative()
                || columnsPerQuery <= 0 || devicesPerQuery <= 0 || lateDevices <= 0) {
            throw new IllegalArgumentException("conduit.rollup 的间隔与数量必须为正数");
        }
    }
}
