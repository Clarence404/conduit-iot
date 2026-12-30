package dev.conduit.transport.http;

import dev.conduit.common.device.DeviceKeyRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * HTTP 上报的设备认证与限流（V1.1-A）。校验通过的结果在内存里留一会儿，不用每个请求都问 server；
 * server 短暂不可达时继续沿用，正在上报的设备不受影响。
 *
 * <p>沿用不会让停用的设备混进来：它的数据到 server 还会再查一次身份，照样拒收。代价只是重置密钥后，旧密钥还能用一小会儿。
 * 内存里只存密钥的 SHA-256。拒绝的结果也留 {@link #DENY_MILLIS}，配错密钥的设备不停重试时不会每次都打到 server。
 */
public class DeviceAuthenticator {

    /** 认证的结论。 */
    public enum Status {
        /** 通过。 */
        OK,
        /** 密钥不对，或设备不存在、已停用、已退役。 */
        DENIED,
        /** 每秒请求数超限。 */
        RATE_LIMITED,
        /** 现在无法校验（server 不可达，且没有可沿用的结果）。 */
        UNAVAILABLE
    }

    /**
     * @param status     结论
     * @param productKey 设备的产品 Key，只有通过时才有
     */
    public record Result(Status status, String productKey) {
    }

    static final long DENY_MILLIS = 5_000;
    /** 记住的设备数上限，超出时先清过期的，仍超出就不再记新的。 */
    static final int MAX_ENTRIES = 200_000;
    /** 同时问 server 的请求数上限：server 卡住时，等它的线程不能占满整个 HTTP 线程池。 */
    private static final int MAX_VERIFYING = 64;
    private static final Logger log = LoggerFactory.getLogger(DeviceAuthenticator.class);

    /** 一台设备最近一次校验的结果与本秒的请求数；读写都在 synchronized(entry) 内。 */
    private static final class Entry {
        private byte[] secretHash;
        private String productKey;
        private long verifiedAt;
        private long second;
        private int count;
    }

    private final DeviceVerifier verifier;
    private final HttpUplinkProperties props;
    private final Clock clock;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Semaphore verifying = new Semaphore(MAX_VERIFYING);
    private volatile boolean failing;

    public DeviceAuthenticator(DeviceVerifier verifier, HttpUplinkProperties props, Clock clock) {
        this.verifier = verifier;
        this.props = props;
        this.clock = clock;
    }

    /** 认证一次请求。 */
    public Result authenticate(String deviceKey, String secret) {
        if (!DeviceKeyRules.isValid(deviceKey) || secret.isEmpty()) {
            return new Result(Status.DENIED, null);
        }
        long now = clock.millis();
        byte[] hash = sha256(secret);
        Entry known = entries.get(deviceKey);
        String stale = null;
        if (known != null) {
            synchronized (known) {
                long age = now - known.verifiedAt;
                if (MessageDigest.isEqual(hash, known.secretHash)) {
                    if (known.productKey == null) {
                        if (age < DENY_MILLIS) {
                            return new Result(Status.DENIED, null);
                        }
                    } else {
                        // 只对密钥正确的请求计数：别人拿错误的密钥狂刷，不能占掉设备自己的额度
                        if (!count(known, now)) {
                            return new Result(Status.RATE_LIMITED, null);
                        }
                        if (age < props.authFresh().toMillis()) {
                            return new Result(Status.OK, known.productKey);
                        }
                        if (age < props.authStale().toMillis()) {
                            stale = known.productKey;
                        }
                    }
                }
            }
        }
        return verify(deviceKey, secret, hash, stale, now);
    }

    private Result verify(String deviceKey, String secret, byte[] hash, String stale, long now) {
        Optional<String> productKey;
        if (!verifying.tryAcquire()) {
            return fallback(stale);
        }
        try {
            productKey = verifier.verify(deviceKey, secret);
            if (failing) {
                failing = false;
                log.info("Verifying device credentials with the server recovered");
            }
        } catch (RuntimeException e) {
            if (!failing) {
                failing = true;
                log.warn("Cannot verify device credentials with the server, reusing recent results for up to {}: {}",
                        props.authStale(), e.toString());
            }
            return fallback(stale);
        } finally {
            verifying.release();
        }
        remember(deviceKey, hash, productKey.orElse(null), now);
        return productKey.map(pk -> new Result(Status.OK, pk)).orElse(new Result(Status.DENIED, null));
    }

    private static Result fallback(String stale) {
        return stale == null ? new Result(Status.UNAVAILABLE, null) : new Result(Status.OK, stale);
    }

    private void remember(String deviceKey, byte[] hash, String productKey, long now) {
        Entry e = entries.get(deviceKey);
        if (e == null) {
            if (entries.size() >= MAX_ENTRIES) {
                evictExpired(now);
                if (entries.size() >= MAX_ENTRIES) {
                    return;
                }
            }
            Entry created = new Entry();
            created.secretHash = hash;
            created.verifiedAt = Long.MIN_VALUE / 2;
            Entry existing = entries.putIfAbsent(deviceKey, created);
            e = existing == null ? created : existing;
        }
        synchronized (e) {
            // 错误的密钥不能顶掉正确的那条，否则别人可以让设备每次都重新校验
            boolean usable = e.productKey != null && now - e.verifiedAt < props.authStale().toMillis();
            if (productKey == null && usable && !MessageDigest.isEqual(hash, e.secretHash)) {
                return;
            }
            e.secretHash = hash;
            e.productKey = productKey;
            e.verifiedAt = now;
        }
    }

    private void evictExpired(long now) {
        entries.values().removeIf(e -> {
            synchronized (e) {
                return now - e.verifiedAt >= (e.productKey == null ? DENY_MILLIS : props.authStale().toMillis());
            }
        });
    }

    private boolean count(Entry e, long now) {
        long second = now / 1000;
        if (e.second != second) {
            e.second = second;
            e.count = 0;
        }
        return ++e.count <= props.maxPerSecond();
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
