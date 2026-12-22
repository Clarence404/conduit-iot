package dev.conduit.server.report;

import dev.conduit.server.web.ApiException;
import org.springframework.http.HttpStatus;

import java.time.Duration;

/**
 * 报表生成 / 发送失败的分类与退避（V0.6-C spec 5.4）。纯函数。
 * <ul>
 *   <li>不重试 {@link Kind#QUERY_ERROR}：异常链上有状态为 400 或 500 的 {@link ApiException}（含 {@code HistoryService}
 *   映射后的 InfluxDB 4xx、{@code HISTORY_SCAN_LIMIT} 与其他查询错误）——同样的查询重试只会得到同样的结果。</li>
 *   <li>其余一律 {@link Kind#RETRYABLE}：503（时序库不可达或 5xx、在线状态不可用）、IO 与超时（{@code IOException}、
 *   {@code SocketTimeoutException}、JDBC 查询超时、{@code TransientDataAccessException}），以及未预期的运行时异常（保守）。</li>
 * </ul>
 */
public final class ReportFailures {

    /** 失败分类。 */
    public enum Kind {
        /** 退避后重试，第 {@link #MAX_ATTEMPTS} 次失败后记 FAILED。 */
        RETRYABLE,
        /** 查询被拒绝，直接 FAILED(QUERY_ERROR)。 */
        QUERY_ERROR
    }

    /** 最多尝试次数：第 5 次失败后记 FAILED。 */
    public static final int MAX_ATTEMPTS = 5;

    private static final Duration BASE = Duration.ofMinutes(1);
    private static final Duration MAX = Duration.ofMinutes(30);

    private ReportFailures() {
    }

    /** 按异常链分类（找到的第一个 {@link ApiException} 决定）。 */
    public static Kind classify(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof ApiException api) {
                HttpStatus status = api.status();
                return status == HttpStatus.BAD_REQUEST || status == HttpStatus.INTERNAL_SERVER_ERROR
                        ? Kind.QUERY_ERROR : Kind.RETRYABLE;
            }
        }
        return Kind.RETRYABLE;
    }

    /**
     * 第 attempts 次失败后的退避：1 分钟起翻倍、封顶 30 分钟（1、2、4、8、16、30…）。
     *
     * @param attempts 库中已累计的失败次数（含本次），小于 1 按 1
     */
    public static Duration backoff(int attempts) {
        int n = Math.max(1, attempts);
        if (n > 6) {
            return MAX;
        }
        Duration d = BASE.multipliedBy(1L << (n - 1));
        return d.compareTo(MAX) > 0 ? MAX : d;
    }
}
