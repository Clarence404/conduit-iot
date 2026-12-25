package org.apache.kafka.clients.producer;

import org.apache.kafka.common.network.TransportLayer;

/** 让测试能包一层登录阶段的读取限制。 */
public final class LoginLimitsAccess {

    private LoginLimitsAccess() {
    }

    public static TransportLayer limit(TransportLayer inner, int max) {
        return new LimitedSaslChannelBuilder.Limited(inner, max);
    }
}
