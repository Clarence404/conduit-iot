package dev.conduit.server.ota;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * OTA 固件升级配置（前缀 conduit.ota，V0.4-C spec 4.3）。时长与数值任一项非正时启动失败；
 * {@code download-base-url} 可为空（启动不失败，发起升级时返回 503 OTA_NOT_CONFIGURED）。
 *
 * @param downloadBaseUrl 设备能访问的 web 入口（如 {@code http://<主机>:8090}），下载地址为它去掉末尾 {@code /} 后拼
 *                        {@code /api/v1/ota/download/<升级 id>}；空串视为未配置
 * @param ackTimeout      确认超时：NOTIFIED 这么久没有任何进度即 TIMED_OUT(NO_ACK)
 * @param sweepInterval   超时清扫间隔
 * @param sweepBatch      每轮清扫最多处理的到期升级数
 * @param retention       终态记录保留时长（按创建时间每天清理）
 * @param maxPackageBytes 固件包大小上限（字节，缺省 64 MiB）
 * @param stagingTtl      选中即上传的暂存包保留时长，超过仍未保存由清扫删除（缺省 24 小时）
 */
@ConfigurationProperties("conduit.ota")
public record OtaProperties(@DefaultValue("") String downloadBaseUrl,
                            @DefaultValue("2m") Duration ackTimeout,
                            @DefaultValue("10s") Duration sweepInterval,
                            @DefaultValue("500") int sweepBatch,
                            @DefaultValue("90d") Duration retention,
                            @DefaultValue("67108864") long maxPackageBytes,
                            @DefaultValue("24h") Duration stagingTtl) {

    /** 缺省的固件包上限 64 MiB。 */
    public static final long DEFAULT_MAX_PACKAGE_BYTES = 64L * 1024 * 1024;

    /** 时长与数值必须为正数，否则启动失败；下载地址去掉首尾空白，null 规整为空串。 */
    public OtaProperties {
        if (!positive(ackTimeout) || !positive(sweepInterval) || sweepBatch <= 0 || !positive(retention)
                || maxPackageBytes <= 0 || !positive(stagingTtl)) {
            throw new IllegalArgumentException("conduit.ota 的 ack-timeout / sweep-interval / sweep-batch / "
                    + "retention / max-package-bytes / staging-ttl 必须为正数");
        }
        downloadBaseUrl = downloadBaseUrl == null ? "" : downloadBaseUrl.strip();
    }

    /** 缺省配置（与 application.yml 一致，下载地址未配置），供不经 Spring 装配的测试使用。 */
    public static OtaProperties defaults() {
        return new OtaProperties("", Duration.ofMinutes(2), Duration.ofSeconds(10), 500, Duration.ofDays(90),
                DEFAULT_MAX_PACKAGE_BYTES, Duration.ofHours(24));
    }

    /** 是否已配置下载地址（未配置时不能发起升级）。 */
    public boolean downloadConfigured() {
        return !downloadBaseUrl.isEmpty();
    }

    private static boolean positive(Duration d) {
        return d != null && !d.isNegative() && !d.isZero();
    }
}
