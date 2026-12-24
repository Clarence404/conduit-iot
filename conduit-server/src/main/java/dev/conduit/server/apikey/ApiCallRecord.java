package dev.conduit.server.apikey;

import java.time.Instant;

/**
 * 一条待写入的 API 密钥调用记录（V0.7-A spec 第 8 节）。不含查询串、请求体、响应体与任何头。
 * <p>构造时把方法与来源 IP 截到列宽，避免一行超长让整批写入失败；路径由调用方先经 {@link #sanitizePath}。
 *
 * @param tenantId   密钥所属租户；平台密钥为 null，写入 platform_api_call_log
 * @param apiKeyId   密钥行 id
 * @param method     HTTP 方法
 * @param path       清洗过的请求路径（不含查询串）
 * @param status     HTTP 状态
 * @param durationMs 耗时毫秒
 * @param clientIp   来源 IP
 * @param calledAt   调用时刻（应用时钟，过滤器入口）
 */
public record ApiCallRecord(Long tenantId, long apiKeyId, String method, String path, int status, int durationMs,
                            String clientIp, Instant calledAt) {

    private static final int MAX_METHOD = 8;
    private static final int MAX_PATH = 256;
    private static final int MAX_IP = 64;

    public ApiCallRecord {
        method = truncate(method, MAX_METHOD);
        clientIp = truncate(clientIp, MAX_IP);
    }

    /**
     * 清洗请求路径：控制字符与 Unicode 行 / 段分隔符换成 {@code _}，截断到 256 字符。
     *
     * @param uri {@code request.getRequestURI()}（本身不含查询串）
     */
    public static String sanitizePath(String uri) {
        String cut = truncate(uri, MAX_PATH);
        StringBuilder out = new StringBuilder(cut.length());
        for (int i = 0; i < cut.length(); i++) {
            char c = cut.charAt(i);
            out.append(Character.isISOControl(c) || c == '\u2028' || c == '\u2029' ? '_' : c);
        }
        return out.toString();
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
