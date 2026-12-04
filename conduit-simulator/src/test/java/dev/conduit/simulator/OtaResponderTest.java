package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link OtaResponder} 的设备侧规则（V0.4-C spec 4.2、8）：下载 → 校验 → 安装的进度顺序、按 id 去重、过期不处理、
 * 同版本只回 inform、演示安装失败 code=3、校验失败 code=2、url 的协议 + 主机 + 端口按配置改写。
 */
class OtaResponderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "dl-token";
    private static final long NOW = 1_764_000_000_000L;

    private byte[] data;
    private FirmwareServer server;

    @BeforeEach
    void startServer() throws Exception {
        data = new byte[100_000];
        new Random(3).nextBytes(data);
        server = new FirmwareServer(data, TOKEN);
    }

    @AfterEach
    void stopServer() {
        server.close();
    }

    private byte[] notification(String id, String version, URI url, String sha256, long expiresAt) {
        ObjectNode n = JSON.createObjectNode().put("id", id).put("version", version).put("url", url.toString())
                .put("token", TOKEN).put("size", data.length).put("sha256", sha256);
        n.putNull("sign");
        n.putNull("signAlg");
        n.put("ts", NOW).put("expiresAt", expiresAt);
        return n.toString().getBytes(StandardCharsets.UTF_8);
    }

    private byte[] notification(String id, String version) {
        return notification(id, version, server.uri(id), FirmwareServer.sha256(data), NOW + 3_600_000);
    }

    private static List<JsonNode> parse(List<byte[]> messages) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        for (byte[] m : messages) {
            out.add(JSON.readTree(m));
        }
        return out;
    }

    private static List<String> steps(List<JsonNode> messages) {
        return messages.stream().map(m -> m.path("method").asText() + ":" + m.path("step").asText()
                + (m.has("percent") ? ":" + m.get("percent").asInt() : "")).toList();
    }

    @Test
    void reportsDownloadVerifyInstallInOrder() throws Exception {
        OtaResponder responder = new OtaResponder("1.0.0", false, "", new FirmwareDownloader());

        List<JsonNode> messages = parse(responder.handle(notification("u-1", "1.1.0"), NOW));

        assertThat(steps(messages)).containsExactly("progress:DOWNLOADING:25", "progress:DOWNLOADING:50",
                "progress:DOWNLOADING:75", "progress:DOWNLOADING:100", "progress:VERIFYING", "progress:INSTALLING");
        assertThat(messages).allSatisfy(m -> assertThat(m.path("id").asText()).isEqualTo("u-1"));
        assertThat(responder.pendingVersion()).isEqualTo("1.1.0");
        assertThat(responder.currentVersion()).isEqualTo("1.0.0");
        assertThat(responder.lastDownloadSha256()).isEqualTo(FirmwareServer.sha256(data));

        responder.installed("1.1.0");

        assertThat(responder.currentVersion()).isEqualTo("1.1.0");
        assertThat(responder.pendingVersion()).isNull();
        JsonNode inform = JSON.readTree(responder.inform());
        assertThat(inform.path("method").asText()).isEqualTo("inform");
        assertThat(inform.path("version").asText()).isEqualTo("1.1.0");
    }

    @Test
    void duplicateIdIgnored() throws Exception {
        OtaResponder responder = new OtaResponder("1.0.0", false, "", new FirmwareDownloader());
        responder.handle(notification("u-1", "1.1.0"), NOW);

        assertThat(responder.handle(notification("u-1", "1.1.0"), NOW + 1000)).isEmpty();
        assertThat(server.ranges).hasSize(1);
    }

    @Test
    void expiredIgnored() {
        OtaResponder responder = new OtaResponder("1.0.0", false, "", new FirmwareDownloader());

        assertThat(responder.handle(notification("u-1", "1.1.0", server.uri("u-1"), FirmwareServer.sha256(data),
                NOW - 1), NOW)).isEmpty();
        assertThat(responder.handle("not json".getBytes(StandardCharsets.UTF_8), NOW)).isEmpty();
        assertThat(responder.pendingVersion()).isNull();
        assertThat(server.ranges).isEmpty();
    }

    @Test
    void sameVersionOnlyInforms() throws Exception {
        OtaResponder responder = new OtaResponder("1.0.0", false, "", new FirmwareDownloader());

        List<JsonNode> messages = parse(responder.handle(notification("u-1", "1.0.0"), NOW));

        assertThat(messages).singleElement().satisfies(m -> {
            assertThat(m.path("method").asText()).isEqualTo("inform");
            assertThat(m.path("version").asText()).isEqualTo("1.0.0");
        });
        assertThat(responder.pendingVersion()).isNull();
        assertThat(server.ranges).isEmpty();
    }

    @Test
    void failingDeviceReportsCode3() throws Exception {
        OtaResponder responder = new OtaResponder("1.0.0", true, "", new FirmwareDownloader());

        List<JsonNode> messages = parse(responder.handle(notification("u-1", "1.1.0"), NOW));

        assertThat(steps(messages)).endsWith("progress:VERIFYING", "progress:INSTALLING", "progress:FAILED");
        JsonNode failed = messages.getLast();
        assertThat(failed.path("code").asInt()).isEqualTo(3);
        assertThat(failed.path("message").asText()).isEqualTo("存储空间不足");
        assertThat(responder.pendingVersion()).isNull();
        assertThat(responder.currentVersion()).isEqualTo("1.0.0");
    }

    @Test
    void checksumFailureReportsCode2() throws Exception {
        OtaResponder responder = new OtaResponder("1.0.0", false, "", new FirmwareDownloader());

        List<JsonNode> messages = parse(responder.handle(
                notification("u-1", "1.1.0", server.uri("u-1"), "f".repeat(64), NOW + 3_600_000), NOW));

        assertThat(steps(messages)).doesNotContain("progress:INSTALLING").endsWith("progress:FAILED");
        assertThat(messages.getLast().path("code").asInt()).isEqualTo(2);
        assertThat(messages.getLast().path("message").asText()).isEqualTo("固件校验失败");
        assertThat(responder.pendingVersion()).isNull();
    }

    @Test
    void urlBaseRewritten() throws Exception {
        // 通知里的地址是设备在容器内访问不到的平台对外地址；改写协议 + 主机 + 端口后经本地服务下载
        OtaResponder responder = new OtaResponder("1.0.0", false, server.base() + "/", new FirmwareDownloader());
        URI external = URI.create("https://platform.invalid:8443" + FirmwareServer.PATH + "u-9");

        List<JsonNode> messages = parse(responder.handle(
                notification("u-9", "1.1.0", external, FirmwareServer.sha256(data), NOW + 3_600_000), NOW));

        assertThat(steps(messages)).endsWith("progress:INSTALLING");
        assertThat(server.ranges).hasSize(1);
        assertThat(OtaResponder.rewrite(external, "http://conduit-web"))
                .isEqualTo(URI.create("http://conduit-web" + FirmwareServer.PATH + "u-9"));
        assertThat(OtaResponder.rewrite(external, "")).isEqualTo(external);
    }
}
