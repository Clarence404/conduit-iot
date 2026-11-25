package dev.conduit.common.command;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 下行流配置（前缀 conduit.bus.down）。
 *
 * @param streamKey 下行流的 Redis key
 * @param maxLen    近似最大长度，超出后最旧条目被裁剪
 */
@ConfigurationProperties(prefix = "conduit.bus.down")
public record DownlinkBusProperties(
        @DefaultValue("conduit:stream:down") String streamKey,
        @DefaultValue("100000") long maxLen) {
}
