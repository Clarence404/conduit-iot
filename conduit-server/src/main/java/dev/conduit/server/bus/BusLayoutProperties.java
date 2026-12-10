package dev.conduit.server.bus;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * server 侧总线布局服务的配置（前缀 conduit.bus.layout）。封口等待与旧流保留期在 {@code conduit.bus.*}
 * （{@link dev.conduit.common.bus.MessageBusProperties}），这里只放布局服务自己的运行参数。
 *
 * @param enabled     是否运行布局服务（初始化、封口、删除旧流）；关闭时流水线不等待布局，按持有者现状读取（测试使用）
 * @param interval    每轮检查的间隔（spec 3.3：每 2 秒）
 * @param lagInterval 采集入库积压仪表 {@code conduit.pipeline.lag{stream}} 的间隔
 */
@ConfigurationProperties(prefix = "conduit.bus.layout")
public record BusLayoutProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("2s") Duration interval,
        @DefaultValue("10s") Duration lagInterval) {

    /** 启动时校验：两个间隔必须为正，否则定时线程无法调度。 */
    public BusLayoutProperties {
        if (interval == null || interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("conduit.bus.layout.interval 必须为正数（实际 " + interval + "）");
        }
        if (lagInterval == null || lagInterval.isNegative() || lagInterval.isZero()) {
            throw new IllegalArgumentException("conduit.bus.layout.lag-interval 必须为正数（实际 " + lagInterval + "）");
        }
    }
}
