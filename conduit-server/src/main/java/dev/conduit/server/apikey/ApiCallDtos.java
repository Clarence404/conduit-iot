package dev.conduit.server.apikey;

import java.time.Instant;

/** API 密钥调用记录接口的数据传输对象（V0.7-A spec 第 8、9 节）。 */
public final class ApiCallDtos {

    private ApiCallDtos() {
    }

    /**
     * 一条调用记录。
     *
     * @param id         记录 id
     * @param method     HTTP 方法
     * @param path       请求路径（不含查询串）
     * @param status     HTTP 状态
     * @param durationMs 耗时毫秒
     * @param clientIp   来源 IP
     * @param calledAt   调用时刻
     */
    public record CallView(long id, String method, String path, int status, int durationMs, String clientIp,
                           Instant calledAt) {
    }
}
