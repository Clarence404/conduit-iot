package dev.conduit.transport.http;

import dev.conduit.transport.http.HttpUplinkParser.Parsed;
import dev.conduit.transport.mqtt.SharedBatcher;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/**
 * HTTP 上报的接收接口（V1.1-A）：设备用自己的 Key 与密钥（HTTP Basic）提交数据，与 MQTT 收到的消息进同一个合批器，
 * <b>写入总线成功后才回 200</b>，因此设备收到 200 就可以删本地副本；其他情况按状态码决定重发或放弃。
 *
 * <p>等待写入期间不占线程（异步响应）。超时后把这批标为放弃：还没写进去的不再写，已写进去的随设备重发按时刻覆盖。
 * 日志不记密钥与正文。
 */
@RestController
public class HttpUplinkController {

    private static final Logger log = LoggerFactory.getLogger(HttpUplinkController.class);

    private final DeviceAuthenticator authenticator;
    private final SharedBatcher batcher;
    private final HttpUplinkProperties props;
    private final Clock clock;
    private final MeterRegistry meters;
    private final Semaphore slots;

    public HttpUplinkController(DeviceAuthenticator authenticator, SharedBatcher batcher, HttpUplinkProperties props,
                                Clock clock, MeterRegistry meters) {
        this.authenticator = authenticator;
        this.batcher = batcher;
        this.props = props;
        this.clock = clock;
        this.meters = meters;
        this.slots = new Semaphore(props.maxConcurrent());
    }

    /** 正文怎么拆：设备自己的数据，或网关代报。 */
    @FunctionalInterface
    private interface Splitter {
        Parsed split(String productKey, String deviceKey, byte[] body, long receivedAt);
    }

    /** 正文超过上限。 */
    private static final class TooLargeException extends IOException {
    }

    /** 设备报自己的数据：一条，或一个数组。 */
    @PostMapping("/api/v1/device-data")
    public DeferredResult<ResponseEntity<Map<String, Object>>> own(HttpServletRequest request) {
        return receive(request, HttpUplinkParser::own);
    }

    /** 网关或采集器代子设备报，正文与 MQTT 的 {@code up/sub/property} 相同。 */
    @PostMapping("/api/v1/device-data/sub-devices")
    public DeferredResult<ResponseEntity<Map<String, Object>>> subDevices(HttpServletRequest request) {
        return receive(request, HttpUplinkParser::subDevices);
    }

    private DeferredResult<ResponseEntity<Map<String, Object>>> receive(HttpServletRequest request, Splitter splitter) {
        if (!slots.tryAcquire()) {
            return done(retryLater("BUSY", "Too many uploads in progress"));
        }
        // 名额归还恰好一次：同步结束时在 finally 里还，转为异步等待时由完成回调还
        boolean waiting = false;
        try {
            String[] credentials = basic(request.getHeader(HttpHeaders.AUTHORIZATION));
            if (credentials == null) {
                return done(unauthorized());
            }
            DeviceAuthenticator.Result auth = authenticator.authenticate(credentials[0], credentials[1]);
            switch (auth.status()) {
                case DENIED -> {
                    return done(unauthorized());
                }
                case RATE_LIMITED -> {
                    return done(error(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                            "At most " + props.maxPerSecond() + " requests per second per device", "1"));
                }
                case UNAVAILABLE -> {
                    return done(retryLater("AUTH_UNAVAILABLE", "Credentials cannot be verified right now"));
                }
                default -> {
                }
            }
            byte[] body;
            try {
                body = body(request);
            } catch (TooLargeException e) {
                return done(error(HttpStatus.PAYLOAD_TOO_LARGE, "BODY_TOO_LARGE",
                        "The body may not exceed 256 KiB, also after decompression", null));
            } catch (ZipException e) {
                return done(error(HttpStatus.BAD_REQUEST, "INVALID_GZIP", "The body is not valid gzip", null));
            } catch (IOException e) {
                return done(error(HttpStatus.BAD_REQUEST, "INCOMPLETE_BODY", "The body could not be read", null));
            }
            Parsed parsed = splitter.split(auth.productKey(), credentials[0], body, clock.millis());
            if (parsed.error() != null) {
                return done(error(HttpStatus.BAD_REQUEST, parsed.error(), "The body cannot be used", null));
            }
            waiting = true;
            return publish(credentials[0], parsed);
        } finally {
            if (!waiting) {
                slots.release();
            }
        }
    }

    private DeferredResult<ResponseEntity<Map<String, Object>>> publish(String deviceKey, Parsed parsed) {
        AtomicBoolean live = new AtomicBoolean(true);
        DeferredResult<ResponseEntity<Map<String, Object>>> result = new DeferredResult<>(
                props.publishTimeout().toMillis(), () -> {
            live.set(false);
            return count(retryLater("NOT_STORED", "The data could not be stored in time"));
        });
        result.onCompletion(() -> {
            live.set(false); // 客户端断开也走这里：没人等结果了，设备会重发
            slots.release();
        });
        batcher.submitGroup(parsed.messages(), live::get, () -> {
            Map<String, Object> reply = new LinkedHashMap<>();
            reply.put("received", parsed.messages().size());
            reply.put("rejected", parsed.rejected());
            result.setResult(count(ResponseEntity.ok(reply)));
        });
        log.debug("HTTP upload from {}: {} message(s), {} rejected", deviceKey, parsed.messages().size(),
                parsed.rejected().size());
        return result;
    }

    /** 读正文，最多 256 KiB；{@code Content-Encoding: gzip} 时解压，解压后同样限制（防压缩炸弹）。 */
    private static byte[] body(HttpServletRequest request) throws IOException {
        InputStream in = request.getInputStream();
        if ("gzip".equalsIgnoreCase(request.getHeader(HttpHeaders.CONTENT_ENCODING))) {
            in = new GZIPInputStream(in);
        }
        byte[] body = in.readNBytes(HttpUplinkParser.MAX_BODY_BYTES + 1);
        if (body.length > HttpUplinkParser.MAX_BODY_BYTES) {
            throw new TooLargeException();
        }
        return body;
    }

    /** 解析 Basic 认证头，返回 {设备 Key, 密钥}；没有或格式不对时为 null。 */
    private static String[] basic(String header) {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
            return null;
        }
        try {
            String text = new String(Base64.getDecoder().decode(header.substring(6).trim()), StandardCharsets.UTF_8);
            int colon = text.indexOf(':');
            return colon < 1 ? null : new String[]{text.substring(0, colon), text.substring(colon + 1)};
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private DeferredResult<ResponseEntity<Map<String, Object>>> done(ResponseEntity<Map<String, Object>> response) {
        DeferredResult<ResponseEntity<Map<String, Object>>> result = new DeferredResult<>();
        result.setResult(count(response));
        return result;
    }

    private ResponseEntity<Map<String, Object>> count(ResponseEntity<Map<String, Object>> response) {
        meters.counter("conduit.transport.http.requests", "status",
                Integer.toString(response.getStatusCode().value())).increment();
        return response;
    }

    private static ResponseEntity<Map<String, Object>> unauthorized() {
        return error(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                "Unknown device, wrong secret, or the device is disabled", null);
    }

    private static ResponseEntity<Map<String, Object>> retryLater(String code, String detail) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, code, detail + "; send the same data again later", "5");
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String detail,
                                                             String retryAfter) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (retryAfter != null) {
            b.header(HttpHeaders.RETRY_AFTER, retryAfter);
        }
        if (status == HttpStatus.UNAUTHORIZED) {
            b.header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"device\"");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status.value());
        body.put("code", code);
        body.put("detail", detail);
        return b.body(body);
    }
}
