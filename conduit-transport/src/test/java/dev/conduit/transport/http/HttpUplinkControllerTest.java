package dev.conduit.transport.http;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.bus.PublishResult;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.transport.mqtt.SharedBatcher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** HTTP 上报接口（V1.1-A）：正文的各种写法、写入总线后才回 200、各种拒绝的状态码与占用名额的归还。 */
class HttpUplinkControllerTest {

    private static final String PATH = "/api/v1/device-data";

    private final MessageBus bus = mock(MessageBus.class);
    private final List<RawMessage> written = new CopyOnWriteArrayList<>();
    private volatile boolean busDown;
    private SharedBatcher batcher;

    private MockMvc mvc(int maxConcurrent) {
        when(bus.publish(anyList())).thenAnswer(call -> {
            if (busDown) {
                throw new IllegalStateException("redis down");
            }
            List<RawMessage> messages = call.getArgument(0);
            written.addAll(messages);
            return messages.stream().map(m -> PublishResult.ok("1-0")).toList();
        });
        batcher = new SharedBatcher(bus, 64, Duration.ofMillis(1), Duration.ofMillis(20));
        HttpUplinkProperties props = new HttpUplinkProperties(true, "http://x", "t", maxConcurrent, 100,
                Duration.ofMillis(400), Duration.ofMinutes(1), Duration.ofMinutes(10));
        DeviceAuthenticator auth = new DeviceAuthenticator((key, secret) -> "good".equals(secret)
                ? Optional.of("pk1") : Optional.empty(), props, Clock.systemUTC());
        return MockMvcBuilders.standaloneSetup(new HttpUplinkController(auth, batcher, props, Clock.systemUTC(),
                new SimpleMeterRegistry())).build();
    }

    @AfterEach
    void close() {
        if (batcher != null) {
            batcher.close();
        }
    }

    private static ResultActions send(MockMvc mvc, MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = mvc.perform(request).andReturn();
        return mvc.perform(asyncDispatch(result));
    }

    private static MockHttpServletRequestBuilder upload(String path, String body) {
        return post(path).with(r -> {
            r.addHeader(HttpHeaders.AUTHORIZATION, HttpHeaders.encodeBasicAuth("dev-1", "good", StandardCharsets.UTF_8)
                    .transform(t -> "Basic " + t));
            return r;
        }).content(body);
    }

    @Test
    void storesOneReportUnchangedThenAnswers200() throws Exception {
        String body = "{\"id\":\"a\",\"ts\":1760400000000,\"params\":{\"t\":23.50}}";
        send(mvc(8), upload(PATH, body)).andExpect(status().isOk())
                .andExpect(content().json("{\"received\":1,\"rejected\":[]}"));
        assertThat(written).singleElement().satisfies(m -> {
            assertThat(m.productKey()).isEqualTo("pk1");
            assertThat(m.deviceKey()).isEqualTo("dev-1");
            assertThat(m.type()).isEqualTo(MessageType.PROPERTY);
            assertThat(new String(m.payload(), StandardCharsets.UTF_8)).isEqualTo(body);
            assertThat(m.attributes()).containsEntry("via", "http");
        });
    }

    @Test
    void keepsUsableItemsAndListsTheOthers() throws Exception {
        send(mvc(8), upload(PATH, "[{\"ts\":1,\"params\":{\"t\":1.10}},5,{\"ts\":2,\"params\":{\"t\":2}}]"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"received\":2,\"rejected\":[{\"index\":1,\"reason\":\"NOT_AN_OBJECT\"}]}"));
        assertThat(written).extracting(m -> new String(m.payload(), StandardCharsets.UTF_8))
                .containsExactly("{\"ts\":1,\"params\":{\"t\":1.10}}", "{\"ts\":2,\"params\":{\"t\":2}}");
    }

    @Test
    void splitsGatewayReportsPerSubDevice() throws Exception {
        send(mvc(8), upload(PATH + "/sub-devices",
                "{\"devices\":[{\"deviceKey\":\"sub-1\",\"params\":{\"t\":1}},{\"deviceKey\":\"sub-2\",\"params\":{\"t\":2}}]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.received").value(2));
        assertThat(written).extracting(RawMessage::deviceKey).containsExactly("sub-1", "sub-2");
        assertThat(written).allSatisfy(m -> assertThat(m.attributes()).containsEntry("gateway", "dev-1")
                .containsEntry("via", "http"));
    }

    @Test
    void acceptsGzipButLimitsTheDecompressedSize() throws Exception {
        MockMvc mvc = mvc(8);
        send(mvc, upload(PATH, "").content(gzip("{\"params\":{\"t\":1}}")).header("Content-Encoding", "gzip"))
                .andExpect(status().isOk());
        send(mvc, upload(PATH, "").content(gzip("[" + " ".repeat(300_000) + "]")).header("Content-Encoding", "gzip"))
                .andExpect(status().isPayloadTooLarge());
        send(mvc, upload(PATH, "not gzip").header("Content-Encoding", "gzip"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_GZIP"));
        send(mvc, upload(PATH, "x".repeat(256 * 1024 + 1))).andExpect(status().isPayloadTooLarge());
        assertThat(written).hasSize(1);
    }

    @Test
    void refusesUnusableBodies() throws Exception {
        MockMvc mvc = mvc(8);
        for (String[] c : new String[][]{{"", "INVALID_JSON"}, {"{", "INVALID_JSON"}, {"3", "INVALID_JSON"},
                {"[]", "EMPTY"}, {"[1]", "NO_USABLE_ITEM"}, {"[" + "{},".repeat(200) + "{}]", "TOO_MANY_ITEMS"}}) {
            send(mvc, upload(PATH, c[0])).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(c[1]));
        }
        send(mvc, upload(PATH + "/sub-devices", "{\"devices\":[{\"params\":{}}]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MISSING_DEVICE_KEY"));
        assertThat(written).isEmpty();
    }

    @Test
    void refusesMissingOrWrongCredentials() throws Exception {
        MockMvc mvc = mvc(8);
        send(mvc, post(PATH).content("{}")).andExpect(status().isUnauthorized())
                .andExpect(header().exists(HttpHeaders.WWW_AUTHENTICATE));
        for (String h : new String[]{"Bearer x", "Basic ***", "Basic " + HttpHeaders.encodeBasicAuth("dev-1", "bad", null)}) {
            send(mvc, post(PATH).header(HttpHeaders.AUTHORIZATION, h).content("{}")).andExpect(status().isUnauthorized());
        }
        assertThat(written).isEmpty();
    }

    /** 总线写不进去：到时间回 503 让设备重发；之后恢复了也不再补写这一批，名额已归还、后面的请求照常。 */
    @Test
    void answers503WhenTheBusIsDownAndRecovers() throws Exception {
        MockMvc mvc = mvc(1);
        busDown = true;
        MvcResult pending = mvc.perform(upload(PATH, "{\"params\":{\"t\":1}}")).andReturn();
        send(mvc, upload(PATH, "{\"params\":{\"t\":2}}")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("BUSY")).andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"));
        // MockMvc 不会自己触发容器的超时，手动触发
        org.springframework.mock.web.MockAsyncContext context =
                (org.springframework.mock.web.MockAsyncContext) pending.getRequest().getAsyncContext();
        for (jakarta.servlet.AsyncListener l : context.getListeners()) {
            l.onTimeout(new jakarta.servlet.AsyncEvent(context));
        }
        mvc.perform(asyncDispatch(pending)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("NOT_STORED"));
        for (jakarta.servlet.AsyncListener l : context.getListeners()) {
            l.onComplete(new jakarta.servlet.AsyncEvent(context));
        }
        busDown = false;
        send(mvc, upload(PATH, "{\"params\":{\"t\":3}}")).andExpect(status().isOk());
        assertThat(written).singleElement().satisfies(m ->
                assertThat(new String(m.payload(), StandardCharsets.UTF_8)).contains("3"));
    }

    private static byte[] gzip(String text) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }
}
