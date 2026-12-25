package dev.conduit.server.webhook;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/**
 * 事件推送配置（前缀 conduit.push，V0.7-B）。时长非正、网段写错时启动失败。除 {@code allowedNetworks} 外只供测试调小。
 *
 * @param allowedNetworks 允许推送的内网网段（CIDR），缺省为空；本机与链路本地地址即使列出也不放行
 * @param poll            查找待发记录的间隔
 * @param connectTimeout  建立连接的超时
 * @param requestTimeout  单次请求从开始到结束的总时长上限
 * @param retention       推送记录保留时长
 * @param dispatcherEnabled 本实例是否发送（测试关闭后手动驱动）
 */
@ConfigurationProperties("conduit.push")
public record WebhookProperties(@DefaultValue({}) List<String> allowedNetworks,
                                @DefaultValue("2s") Duration poll,
                                @DefaultValue("3s") Duration connectTimeout,
                                @DefaultValue("10s") Duration requestTimeout,
                                @DefaultValue("30d") Duration retention,
                                @DefaultValue("true") boolean dispatcherEnabled) {

    public WebhookProperties {
        for (Duration d : new Duration[]{poll, connectTimeout, requestTimeout, retention}) {
            if (d == null || d.isNegative() || d.isZero()) {
                throw new IllegalArgumentException("conduit.push 的时长必须为正数");
            }
        }
        allowedNetworks = allowedNetworks == null ? List.of()
                : allowedNetworks.stream().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }
}
