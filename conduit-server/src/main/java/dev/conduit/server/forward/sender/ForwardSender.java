package dev.conduit.server.forward.sender;

import dev.conduit.server.forward.DataForward;
import dev.conduit.server.webhook.WebhookHttpClient.Result;

import java.time.Duration;
import java.util.List;

/**
 * 一种转发方式（V0.7-B 第二批）。取数、重试、记录都与方式无关，以后增加一种方式只需实现它。
 * 所有连接必须经 {@code WebhookHttpClient.resolvePermitted} 检查地址。调用在平台线程上进行，可以阻塞，但总时长须明显小于认领租约。
 */
public interface ForwardSender {

    /** 失败类别（另见 {@code WebhookHttpClient} 中的通用类别）：账号或密码不对、主题不存在、对方拒绝。 */
    String AUTH_FAILED = "AUTH_FAILED";
    String TOPIC_NOT_FOUND = "TOPIC_NOT_FOUND";
    String REJECTED = "REJECTED";

    /**
     * 解密后的凭据，没有的为 null；不得写日志。
     *
     * @param previous 旧签名密钥，过渡期外为 null
     */
    record Credentials(String secret, String previous, String authorization, String password) {
        @Override
        public String toString() {
            return "Credentials[***]";
        }
    }

    /**
     * 要发的一批。
     *
     * @param event   {@code telemetry} 或 {@code test}
     * @param tenant  租户编码
     * @param records 每条数据的 JSON 原文
     */
    record Batch(String id, String event, String tenant, List<String> records) {
    }

    DataForward.Type type();

    /** 发送一批，全部被对方确认才算成功；从不抛异常。 */
    Result send(DataForward f, Credentials c, Batch batch);

    /** 关闭闲置超过该时长的连接；没有长连接的方式不做事。 */
    default void closeIdle(Duration idle) {
    }

    /** 立即关闭一个转发的连接（测试发送后、停止时）。 */
    default void close(long forwardId) {
    }
}
