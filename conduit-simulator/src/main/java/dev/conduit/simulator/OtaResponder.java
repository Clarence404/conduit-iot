package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模拟设备对 OTA 固件升级的处理逻辑（不含 MQTT，V0.4-C spec 4.2、8 的设备侧要求）：
 * <ul>
 *   <li>收到升级通知：同一 id 只处理一次（最近 100 个），已过 {@code expiresAt} 或缺字段不处理；
 *   目标版本等于当前版本时只回一条 {@code inform}（平台据此记为成功）；</li>
 *   <li>否则经 {@link FirmwareDownloader} 下载（每满 25 % 一条 DOWNLOADING），校验 SHA-256（VERIFYING），通过后
 *   INSTALLING 并把目标版本记为「已安装、待重启」（{@link #pendingVersion()}）；重启（断开后重连）前由调用方
 *   {@link #installed(String)}，之后的 {@code inform} 报新版本；</li>
 *   <li>失败：下载失败 FAILED code=1「固件下载失败」；校验不符 FAILED code=2「固件校验失败」；
 *   {@code failsInstall} 的设备 INSTALLING 之后 FAILED code=3「存储空间不足」（演示失败），版本不变；</li>
 *   <li>{@code urlBase} 非空时把通知里 url 的协议 + 主机 + 端口替换为它（容器内经 {@code http://conduit-web} 访问）。</li>
 * </ul>
 * 当前版本只在内存（模拟器重启后回到初始版本）。不记录令牌与固件内容。
 * {@link #handle} 会同步下载，串行执行（synchronized）；版本的读写用 volatile，下载期间重连发 {@code inform} 不被阻塞。
 */
public final class OtaResponder {

    private static final Logger log = LoggerFactory.getLogger(OtaResponder.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int REMEMBERED_IDS = 100;
    static final int CODE_DOWNLOAD_FAILED = 1;
    static final int CODE_CHECKSUM_FAILED = 2;
    static final int CODE_NO_STORAGE = 3;

    private final boolean failsInstall;
    private final String urlBase;
    private final FirmwareDownloader downloader;
    private final Set<String> handledIds = Collections.newSetFromMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > REMEMBERED_IDS;
        }
    });

    private volatile String currentVersion;
    private volatile String pendingVersion;
    private volatile String lastDownloadSha256;

    /**
     * @param initialVersion 启动时的固件版本
     * @param failsInstall   是否在安装阶段恒报失败（演示「存储空间不足」）
     * @param urlBase        下载地址改写的「协议 + 主机 + 端口」，空串表示不改写
     */
    public OtaResponder(String initialVersion, boolean failsInstall, String urlBase, FirmwareDownloader downloader) {
        this.currentVersion = initialVersion;
        this.failsInstall = failsInstall;
        this.urlBase = urlBase == null ? "" : urlBase;
        this.downloader = downloader;
    }

    /** 当前运行的固件版本（{@code inform} 上报的值）。 */
    public String currentVersion() {
        return currentVersion;
    }

    /** 已安装、等重启生效的版本；没有为 null。 */
    public String pendingVersion() {
        return pendingVersion;
    }

    /** 最近一次完整下载内容的 SHA-256（小写十六进制，未下载过为 null），e2e 用来核对设备收到的文件。 */
    public String lastDownloadSha256() {
        return lastDownloadSha256;
    }

    /** 重启完成：version 成为当前版本，清除待生效版本。 */
    public void installed(String version) {
        currentVersion = version;
        if (version.equals(pendingVersion)) {
            pendingVersion = null;
        }
    }

    /** 版本上报 {@code {"method":"inform","version":当前版本}}，每次连上后发一次。 */
    public byte[] inform() {
        return JSON.createObjectNode().put("method", "inform").put("version", currentVersion).toString()
                .getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 处理一条升级通知（同步下载）。
     *
     * @param payload 下发载荷
     * @param now     当前时刻（毫秒），与 expiresAt 比较
     * @return 依序要发到 up/ota 的报文；载荷非法、缺字段、已过期或重复 id 时为空列表
     */
    public synchronized List<byte[]> handle(byte[] payload, long now) {
        JsonNode root;
        try {
            root = JSON.readTree(payload);
        } catch (IOException | RuntimeException e) {
            log.debug("Ignoring unparseable OTA payload");
            return List.of();
        }
        if (root == null || !text(root, "id") || !text(root, "version") || !text(root, "url") || !text(root, "token")
                || !text(root, "sha256") || !root.path("size").isIntegralNumber()) {
            log.debug("Ignoring OTA payload with missing fields");
            return List.of();
        }
        String id = root.get("id").asText();
        if (handledIds.contains(id)) {
            log.debug("Ignoring duplicate OTA notification id={}", id);
            return List.of();
        }
        if (!root.path("expiresAt").isIntegralNumber() || now > root.get("expiresAt").asLong()) {
            log.debug("Ignoring expired or malformed OTA notification id={}", id);
            return List.of();
        }
        handledIds.add(id);
        String version = root.get("version").asText();
        if (version.equals(currentVersion)) {
            return List.of(inform());
        }
        List<byte[]> out = new ArrayList<>();
        URI url = rewrite(URI.create(root.get("url").asText()), urlBase);
        byte[] data = downloader.fetch(url, root.get("token").asText(), root.get("size").asLong(),
                percent -> out.add(progress(id, "DOWNLOADING", percent, null, null)));
        if (data == null) {
            out.add(progress(id, "FAILED", null, CODE_DOWNLOAD_FAILED, "固件下载失败"));
            return out;
        }
        String sha256 = FirmwareDownloader.sha256Hex(data);
        lastDownloadSha256 = sha256;
        out.add(progress(id, "VERIFYING", null, null, null));
        if (!sha256.equalsIgnoreCase(root.get("sha256").asText())) {
            out.add(progress(id, "FAILED", null, CODE_CHECKSUM_FAILED, "固件校验失败"));
            return out;
        }
        out.add(progress(id, "INSTALLING", null, null, null));
        if (failsInstall) {
            out.add(progress(id, "FAILED", null, CODE_NO_STORAGE, "存储空间不足"));
            return out;
        }
        pendingVersion = version;
        log.debug("OTA upgrade {} to version {} installed, waiting for restart", id, version);
        return out;
    }

    /**
     * 把 url 的协议 + 主机 + 端口替换为 base（去掉末尾的 /），路径与查询串不变；base 为空返回原 url。
     */
    static URI rewrite(URI url, String base) {
        if (base == null || base.isBlank()) {
            return url;
        }
        String prefix = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        String rest = url.getRawPath() == null ? "" : url.getRawPath();
        if (url.getRawQuery() != null) {
            rest += "?" + url.getRawQuery();
        }
        return URI.create(prefix + rest);
    }

    private static boolean text(JsonNode root, String field) {
        return root.path(field).isTextual() && !root.get(field).asText().isEmpty();
    }

    private static byte[] progress(String id, String step, Integer percent, Integer code, String message) {
        ObjectNode out = JSON.createObjectNode().put("method", "progress").put("id", id).put("step", step);
        if (percent != null) {
            out.put("percent", percent);
        }
        if (code != null) {
            out.put("code", code);
        }
        if (message != null) {
            out.put("message", message);
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }
}
