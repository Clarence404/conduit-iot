package dev.conduit.transport.http;

import java.util.Optional;

/** 向 server 校验设备密钥（V1.1-A）；密钥的哈希只有 server 能查，transport 不接触。 */
@FunctionalInterface
public interface DeviceVerifier {

    /**
     * 校验一次。
     *
     * @return 通过时为设备的产品 Key；密钥不对，或设备不存在、已停用、已退役时为空
     * @throws RuntimeException server 不可达或出错，此时不能断定密钥对错
     */
    Optional<String> verify(String deviceKey, String secret);
}
