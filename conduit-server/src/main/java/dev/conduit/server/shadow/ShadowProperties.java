package dev.conduit.server.shadow;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 设备影子重发配置（前缀 conduit.shadow，V0.4-A2 spec 6.2 第 4 条）。
 * 同一版本第 n 次下发后的退避为 {@code min(backoffBase × 2^(n-1), backoffMax)}；版本变化时从 backoffBase 重新算起。
 *
 * @param sweepInterval 重发清扫间隔
 * @param batch         每轮最多处理的到期设备数
 * @param backoffBase   第一次下发后的退避
 * @param backoffMax    退避上限
 * @param getMinInterval 设备 {@code get} 的节流间隔：同一版本在这段时间内已下发给该设备时，{@code get} 不再下发
 */
@ConfigurationProperties("conduit.shadow")
public record ShadowProperties(@DefaultValue("10s") Duration sweepInterval,
                               @DefaultValue("500") int batch,
                               @DefaultValue("30s") Duration backoffBase,
                               @DefaultValue("10m") Duration backoffMax,
                               @DefaultValue("5s") Duration getMinInterval) {

    /** 退避指数的上限（2^30 倍已远超任何合理的上限），SQL 与 Java 两边一致，避免溢出。 */
    public static final int MAX_EXPONENT = 30;

    /** 五项必须为正数，且上限不小于起始退避，否则启动失败。 */
    public ShadowProperties {
        if (!positive(sweepInterval) || batch <= 0 || !positive(backoffBase) || !positive(backoffMax)
                || !positive(getMinInterval)) {
            throw new IllegalArgumentException("conduit.shadow 的 sweep-interval / batch / backoff-base / backoff-max / "
                    + "get-min-interval 必须为正数");
        }
        if (backoffMax.compareTo(backoffBase) < 0) {
            throw new IllegalArgumentException("conduit.shadow.backoff-max 不能小于 backoff-base");
        }
    }

    /** 缺省配置（与 application.yml 一致），供不经 Spring 装配的测试使用。 */
    public static ShadowProperties defaults() {
        return new ShadowProperties(Duration.ofSeconds(10), 500, Duration.ofSeconds(30), Duration.ofMinutes(10),
                Duration.ofSeconds(5));
    }

    /**
     * 同一版本已下发 attempts 次后的退避：{@code min(backoffBase × 2^(attempts-1), backoffMax)}，attempts ≤ 1 为 backoffBase。
     * 与 {@code ShadowSweepMapper.findDue} 的 SQL 一致。
     */
    public Duration backoff(int attempts) {
        int exp = Math.min(Math.max(attempts - 1, 0), MAX_EXPONENT);
        Duration d = backoffBase.multipliedBy(1L << exp);
        return d.compareTo(backoffMax) > 0 ? backoffMax : d;
    }

    private static boolean positive(Duration d) {
        return d != null && !d.isNegative() && !d.isZero();
    }
}
