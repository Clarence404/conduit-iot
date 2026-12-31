package dev.conduit.transport.coap;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.message.UplinkVia;
import dev.conduit.transport.http.DeviceAuthenticator;
import dev.conduit.transport.http.HttpUplinkParser;
import dev.conduit.transport.http.HttpUplinkParser.Parsed;
import dev.conduit.transport.mqtt.SharedBatcher;
import io.micrometer.core.instrument.MeterRegistry;
import org.eclipse.californium.core.CoapResource;
import org.eclipse.californium.core.coap.CoAP.ResponseCode;
import org.eclipse.californium.core.coap.MediaTypeRegistry;
import org.eclipse.californium.core.coap.Response;
import org.eclipse.californium.core.server.resources.CoapExchange;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 设备用 CoAP 上报的入口（V1.1-D）：{@code POST /device-data?key=设备Key&secret=设备密钥}，正文与 HTTP 上报相同。
 * 不用登录，每个请求自带身份，设备重启后马上能报；<b>写入总线成功后才回 2.04</b>，设备收到就可以删本地副本。
 *
 * <p>其他回复：4.00 正文不能用、4.01 身份不对、4.29 太快、5.03 稍后原样重发。大于一个报文的正文由 Californium
 * 按块收齐后才到这里。日志与指标不记密钥和正文。
 */
final class CoapUplinkResource extends CoapResource {

    static final String NAME = "device-data";
    /** 还没有结果时先回一个空确认：设备等不到确认，2 秒左右就会重传。能直接带上结果时不发，省一次通信。 */
    private static final long ACCEPT_AFTER_MILLIS = 1000;
    private static final long RETRY_SECONDS = 5;
    private static final Logger log = LoggerFactory.getLogger(CoapUplinkResource.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DeviceAuthenticator authenticator;
    private final SharedBatcher batcher;
    private final CoapUplinkProperties props;
    private final Clock clock;
    private final MeterRegistry meters;
    private final Semaphore slots;
    private final ExecutorService workers;
    private final ScheduledExecutorService timer;

    /**
     * @param workers 执行校验的线程：校验可能要问 server，不能占住 Californium 的收发线程
     * @param timer   到时确认与超时
     */
    CoapUplinkResource(DeviceAuthenticator authenticator, SharedBatcher batcher, CoapUplinkProperties props,
                       Clock clock, MeterRegistry meters, ExecutorService workers, ScheduledExecutorService timer) {
        super(NAME, false);
        this.authenticator = authenticator;
        this.batcher = batcher;
        this.props = props;
        this.clock = clock;
        this.meters = meters;
        this.slots = new Semaphore(props.maxConcurrent());
        this.workers = workers;
        this.timer = timer;
    }

    @Override
    public void handlePOST(CoapExchange exchange) {
        if (!slots.tryAcquire()) {
            respond(exchange, ResponseCode.SERVICE_UNAVAILABLE, "BUSY", null);
            return;
        }
        Reply reply = new Reply(exchange);
        try {
            workers.execute(() -> {
                try {
                    receive(exchange, reply);
                } catch (RuntimeException e) {
                    log.warn("Handling a CoAP upload failed: {}", e.toString());
                    reply.send(ResponseCode.SERVICE_UNAVAILABLE, "NOT_STORED", null);
                }
            });
        } catch (RuntimeException e) {
            reply.send(ResponseCode.SERVICE_UNAVAILABLE, "BUSY", null);
        }
    }

    private void receive(CoapExchange exchange, Reply reply) {
        String key = exchange.getQueryParameter("key");
        String secret = exchange.getQueryParameter("secret");
        DeviceAuthenticator.Result auth = key == null || secret == null
                ? new DeviceAuthenticator.Result(DeviceAuthenticator.Status.DENIED, null)
                : authenticator.authenticate(key, secret);
        switch (auth.status()) {
            case DENIED -> reply.send(ResponseCode.UNAUTHORIZED, "UNAUTHORIZED", null);
            case RATE_LIMITED -> reply.send(ResponseCode.TOO_MANY_REQUESTS, "RATE_LIMITED", null);
            case UNAVAILABLE -> reply.send(ResponseCode.SERVICE_UNAVAILABLE, "AUTH_UNAVAILABLE", null);
            case OK -> {
                Parsed parsed = HttpUplinkParser.own(auth.productKey(), key, exchange.getRequestPayload(),
                        clock.millis(), UplinkVia.COAP);
                if (parsed.error() != null) {
                    reply.send(ResponseCode.BAD_REQUEST, parsed.error(), null);
                    return;
                }
                // 有几条不能用时才带正文，平常回复越短越省电
                batcher.submitGroup(parsed.messages(), reply::waiting, () -> reply.send(ResponseCode.CHANGED, null,
                        parsed.rejected().isEmpty() ? null
                                : Map.of("received", parsed.messages().size(), "rejected", parsed.rejected())));
                log.debug("CoAP upload from {}: {} message(s), {} rejected", key, parsed.messages().size(),
                        parsed.rejected().size());
            }
        }
    }

    /** 一个请求的回复：只发一次；到时没有结果先确认收到，再到时让设备重发。 */
    private final class Reply {
        private final CoapExchange exchange;
        private final AtomicBoolean done = new AtomicBoolean();

        Reply(CoapExchange exchange) {
            this.exchange = exchange;
            timer.schedule(() -> {
                if (waiting()) {
                    exchange.accept();
                }
            }, ACCEPT_AFTER_MILLIS, TimeUnit.MILLISECONDS);
            timer.schedule(() -> send(ResponseCode.SERVICE_UNAVAILABLE, "NOT_STORED", null),
                    props.publishTimeout().toMillis(), TimeUnit.MILLISECONDS);
        }

        /** 还没有回复；超时之后没写进总线的不再写。 */
        boolean waiting() {
            return !done.get();
        }

        void send(ResponseCode code, String error, Map<String, Object> body) {
            if (done.compareAndSet(false, true)) {
                slots.release();
                respond(exchange, code, error, body);
            }
        }
    }

    private void respond(CoapExchange exchange, ResponseCode code, String error, Map<String, Object> body) {
        Response response = new Response(code);
        if (code == ResponseCode.SERVICE_UNAVAILABLE || code == ResponseCode.TOO_MANY_REQUESTS) {
            response.getOptions().setMaxAge(code == ResponseCode.TOO_MANY_REQUESTS ? 1 : RETRY_SECONDS);
        }
        Map<String, Object> content = new LinkedHashMap<>();
        if (error != null) {
            content.put("code", error);
        }
        if (body != null) {
            content.putAll(body);
        }
        if (!content.isEmpty()) {
            try {
                response.setPayload(JSON.writeValueAsBytes(content));
                response.getOptions().setContentFormat(MediaTypeRegistry.APPLICATION_JSON);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }
        meters.counter("conduit.transport.coap.requests", "status", code.text).increment();
        exchange.respond(response);
    }
}
