package dev.conduit.server.command;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 设备指令配置（前缀 conduit.command）。
 *
 * @param maxPendingPerDevice 同一设备未结束（PENDING / SENT）指令的上限，超出后下发返回 409 TOO_MANY_PENDING
 * @param dispatchGrace       PENDING 指令过期后再等 transport 发送报告的宽限期，之后清扫判为 TIMED_OUT
 * @param retention           指令记录保留时长
 * @param sweepInterval       超时清扫间隔
 */
@ConfigurationProperties("conduit.command")
public record CommandProperties(@DefaultValue("5") int maxPendingPerDevice,
                                @DefaultValue("30s") Duration dispatchGrace,
                                @DefaultValue("90d") Duration retention,
                                @DefaultValue("2s") Duration sweepInterval) {
}
