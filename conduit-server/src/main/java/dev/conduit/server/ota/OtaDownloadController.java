package dev.conduit.server.ota;

import dev.conduit.server.device.Device;
import dev.conduit.server.tenant.Tenant;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.OtaDownloadMapper;
import dev.conduit.server.tenant.system.OtaDownloadMapper.DownloadTarget;
import dev.conduit.server.web.ApiException;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.Optional;

/**
 * 固件令牌下载 {@code GET /api/v1/ota/download/{id}}（V0.4-C spec 4.2、4.3）。设备不持有 JWT：SecurityConfig 对该路径
 * permitAll、权限网关放行，只凭升级通知里的一次性令牌（{@code Authorization: Bearer <token>}）鉴权。
 * <p>流程：经 {@link OtaDownloadMapper} 以 {@code TenantContext.callAsSystem("ota-download")} 按升级 id 查出升级、租户与包
 * （每次请求一行 INFO）→ 令牌 SHA-256 常量时间比较、升级为 NOTIFIED / IN_PROGRESS、未过 expires_at、设备为 ENABLED、
 * 租户为 ACTIVE、包仍存在，任一不满足一律 404 且不区分原因 → 解析 Range（单段 206、无 Range 或多段 200、越界 416）→ 在升级所属租户的上下文中经
 * {@link OtaPackageStore#read} 逐块写出（每次只持有一块）。下载不改升级状态（以设备进度为准）。
 * <p>在请求线程上同步写出，不用 {@code StreamingResponseBody}：异步请求有容器的异步超时（默认 30 秒），
 * 慢速设备下载大文件会被中途掐断；同步写出也让租户上下文与请求线程一致。
 * <p>开始写出之后（响应头可能已发出）任何意外错误（固件块缺失、数据库读取失败等；客户端断开除外）：记 ERROR 并抛
 * {@link DownloadAbortedException}，全局异常处理器经标记接口原样重抛、不转换（响应已提交，再写 problem JSON 会混进固件内容），由容器
 * 立即断开连接，设备看到的是不完整的响应而不是「成功」的截断文件。客户端中途断开只记一行 INFO 与 DEBUG 原因。
 * <p>日志：每次请求一行 INFO（升级 id、Range、结果状态码）；id 与 Range 来自请求，先截断到 64 字符并替换控制字符
 * （{@link #safe}）；绝不记录令牌、令牌哈希与 {@code Authorization}。
 */
@RestController
public class OtaDownloadController {

    private static final Logger log = LoggerFactory.getLogger(OtaDownloadController.class);

    private static final String BEARER = "bearer ";

    private final OtaDownloadMapper downloads;
    private final OtaPackageStore store;
    private final Clock clock;

    public OtaDownloadController(OtaDownloadMapper downloads, OtaPackageStore store, Clock clock) {
        this.downloads = downloads;
        this.store = store;
        this.clock = clock;
    }

    /**
     * 下载固件（全文件或单段区间）。
     *
     * @param id            升级 id
     * @param authorization {@code Bearer <令牌>}
     * @param range         可选的 {@code Range} 请求头
     * @throws ApiException 404 令牌缺失或错误、升级不存在 / 已结束 / 已过期、设备非启用、租户已停用、包已删除
     */
    @GetMapping("/api/v1/ota/download/{id}")
    public void download(@PathVariable String id,
                         @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
                         @RequestHeader(value = HttpHeaders.RANGE, required = false) String range,
                         HttpServletResponse response) throws IOException {
        String logId = safe(id);
        String logRange = safe(range);
        DownloadTarget target = authorize(id, bearerToken(authorization));
        if (target == null) {
            log.info("OTA download: id={} range={} status=404", logId, logRange);
            throw ApiException.legacyNotFound("资源不存在");
        }

        long size = target.size();
        Optional<ByteRange> parsed;
        try {
            parsed = ByteRange.parse(range, size);
        } catch (ByteRange.RangeNotSatisfiableException e) {
            log.info("OTA download: id={} range={} status=416", logId, logRange);
            response.setStatus(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value());
            response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + size);
            response.setContentLength(0);
            return;
        }
        ByteRange slice = parsed.orElse(new ByteRange(0, size - 1));
        int status = parsed.isPresent() ? HttpStatus.PARTIAL_CONTENT.value() : HttpStatus.OK.value();

        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        response.setHeader(HttpHeaders.ETAG, "\"" + target.sha256() + "\"");
        response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
        // 内容只凭令牌获取：不让中间代理缓存
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setContentLengthLong(slice.length());
        if (parsed.isPresent()) {
            response.setHeader(HttpHeaders.CONTENT_RANGE,
                    "bytes " + slice.from() + "-" + slice.toInclusive() + "/" + size);
        }

        OutputStream out = response.getOutputStream();
        try {
            TenantContext.callAs(target.tenantId(), () -> {
                try {
                    store.read(target.packageId(), slice.from(), slice.toInclusive(), out);
                    out.flush();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return null;
            });
        } catch (UncheckedIOException e) {
            // 客户端中途断开（断点续传的常态），不是服务端错误
            log.info("OTA download: id={} range={} status={} aborted by client", logId, logRange, status);
            log.debug("OTA download {} client abort: {}", logId, e.getCause().toString());
            return;
        } catch (RuntimeException e) {
            // 已开始写出：不能再改状态码或写错误体，只能中断连接（块缺失、数据库读取失败等）
            log.error("OTA download aborted mid-stream: id={} packageId={} range={} cause={}", logId,
                    target.packageId(), logRange, e.toString());
            throw new DownloadAbortedException(id);
        }
        log.info("OTA download: id={} range={} status={}", logId, logRange, status);
    }

    /**
     * 查出下载目标并校验令牌与状态；任一不满足返回 null（调用方统一 404）。令牌缺失时不查库。
     */
    private DownloadTarget authorize(String id, String token) {
        if (token == null || id == null || id.length() > 64) {
            return null;
        }
        DownloadTarget target = TenantContext.callAsSystem("ota-download", () -> downloads.findForDownload(id));
        if (target == null || target.tokenHash() == null) {
            return null;
        }
        boolean tokenOk = MessageDigest.isEqual(
                OtaUpgradeService.tokenHash(token).getBytes(StandardCharsets.US_ASCII),
                target.tokenHash().strip().getBytes(StandardCharsets.US_ASCII));
        boolean active = OtaUpgrade.ACTIVE_STATES.contains(target.state());
        boolean unexpired = target.expiresAt() != null && target.expiresAt().isAfter(OffsetDateTime.now(clock));
        boolean enabled = Device.ENABLED.equals(target.deviceStatus());
        boolean tenantActive = Tenant.ACTIVE.equals(target.tenantStatus());
        boolean hasPackage = target.packageId() != null && target.size() > 0 && target.sha256() != null;
        return tokenOk && active && unexpired && enabled && tenantActive && hasPackage ? target : null;
    }

    /**
     * 日志前清洗请求中的 id / Range：截断到 64 字符、控制字符替换为 {@code ?}，防止日志注入与超长行。null 原样返回。
     */
    static String safe(String value) {
        if (value == null) {
            return null;
        }
        String cut = value.length() > 64 ? value.substring(0, 64) : value;
        StringBuilder sb = new StringBuilder(cut.length());
        for (int i = 0; i < cut.length(); i++) {
            char c = cut.charAt(i);
            sb.append(Character.isISOControl(c) ? '?' : c);
        }
        return sb.toString();
    }

    /** 取 {@code Authorization: Bearer <token>} 中的令牌（方案名不区分大小写）；没有或不是 Bearer 返回 null。 */
    static String bearerToken(String authorization) {
        if (authorization == null || authorization.length() <= BEARER.length()
                || !authorization.substring(0, BEARER.length()).toLowerCase(Locale.ROOT).equals(BEARER)) {
            return null;
        }
        String token = authorization.substring(BEARER.length()).strip();
        return token.isEmpty() ? null : token;
    }

    /**
     * 开始写出后无法完成下载（固件块缺失、数据库读取失败等）。实现标记接口
     * {@link dev.conduit.server.web.StreamAbortedException}，全局兜底处理器原样重抛、不转换也不再记日志：抛到容器后，
     * 响应已提交，容器立即断开连接，设备得到不完整的响应。
     */
    static class DownloadAbortedException extends RuntimeException implements dev.conduit.server.web.StreamAbortedException {
        DownloadAbortedException(String upgradeId) {
            super("OTA download aborted: " + upgradeId);
        }
    }
}
