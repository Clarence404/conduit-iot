package dev.conduit.server.ota;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchContext;
import dev.conduit.server.batch.BatchLeaseFence;
import dev.conduit.server.command.CommandIds;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.device.gateway.DownlinkRouter;
import dev.conduit.server.ota.OtaDtos.IssueRequest;
import dev.conduit.server.ota.OtaDtos.UpgradeView;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 单台固件升级的发起、取消与查询（V0.4-C spec 4.3）。
 * <p>设备一律经 {@link DeviceService#require} 取得（租户与项目 / 站点范围过滤，范围外 404），再按 device_id 读写升级。
 * <p><b>发起</b>：范围 404 → 缺包 id 400 INVALID_REQUEST → 未配置下载地址 503 OTA_NOT_CONFIGURED → 已退役 409 DEVICE_RETIRED →
 * 停用 409 DEVICE_DISABLED →
 * 不在线 409 DEVICE_OFFLINE → 经网关在线 409 SUB_DEVICE_VIA_GATEWAY（V0.4-D，批量同样抛出，执行器记 SKIPPED）→ 包不存在或不属于设备的产品 404 PACKAGE_NOT_FOUND → 已上报版本等于目标 409 ALREADY_AT_VERSION
 * （未上报过版本的照常发起）→ 有效期不在 5～1440 分钟 400 → 事务内（批量时先经租约栅栏锁任务行）锁设备行并复核、
 * 以共享锁锁包行（与删除包互斥）、把原有进行中的升级记为 CANCELLED(SUPERSEDED)、插入 NOTIFIED → 提交后写下行流（条目种类 OTA）。
 * 数据库只存令牌哈希、平台不能重新生成同一通知：写流失败时在新事务里把该升级作废（CANCELLED / DISPATCH_FAILED），单台接口
 * 返回 503 OTA_DISPATCH_FAILED。
 * <p>锁顺序：任务行 → 设备行 → 包行（共享）→ 升级行。
 * <p>令牌：32 字节随机数的 Base64URL（无填充），只出现在下行通知里；库中只存其 UTF-8 字节的 SHA-256 小写十六进制
 * （{@link #tokenHash}，下载时按同一算法常量时间比较）。注意通知报文（含明文令牌）作为 Redis 下行流
 * {@code conduit:stream:down} 的条目保存到被 MAXLEN 修剪为止：能读 Redis 的人可在升级有效期内下载该固件（spec 第 14 节
 * 已知限制）。
 * <p>日志：发起、取消各一行 INFO（升级 id、设备、目标版本、操作人）；绝不记录令牌、令牌哈希或下发报文。
 */
@Service
public class OtaUpgradeService {

    private static final Logger log = LoggerFactory.getLogger(OtaUpgradeService.class);

    /** 下行 topic 后缀，transport 拼为 {@code conduit/{pk}/{dk}/down/ota}。 */
    static final String OTA_TOPIC = "down/ota";
    /** 升级 id 前缀（同时是协议中的 id、下行条目 id 与下载地址的最后一段）。 */
    static final String ID_PREFIX = "u-";
    /** 下载地址中升级 id 之前的路径。 */
    static final String DOWNLOAD_PATH = "/api/v1/ota/download/";
    /** 下行条目的 MQTT 消息过期时长；升级本身的有效期另见 expires_at。 */
    static final Duration ENTRY_TTL = Duration.ofSeconds(60);
    /** 有效期（分钟）缺省值与范围（批量升级的载荷校验共用）。 */
    public static final int DEFAULT_TIMEOUT_MINUTES = 60;
    public static final int MIN_TIMEOUT_MINUTES = 5;
    public static final int MAX_TIMEOUT_MINUTES = 1440;
    /** 令牌随机字节数。 */
    static final int TOKEN_BYTES = 32;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final DeviceService devices;
    private final DeviceMapper deviceMapper;
    private final ProductMapper products;
    private final PresenceStore presence;
    private final OtaPackageService packageService;
    private final OtaPackageMapper packages;
    private final OtaUpgradeMapper upgrades;
    private final ActiveUpgrades activeUpgrades;
    private final DownlinkBus downlink;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;
    private final OtaProperties props;
    private final BatchLeaseFence fence;

    public OtaUpgradeService(DeviceService devices, DeviceMapper deviceMapper, ProductMapper products,
                             PresenceStore presence, OtaPackageService packageService, OtaPackageMapper packages,
                             OtaUpgradeMapper upgrades, ActiveUpgrades activeUpgrades, DownlinkBus downlink,
                             TransactionTemplate tx, ObjectMapper json, Clock clock, OtaProperties props,
                             BatchLeaseFence fence) {
        this.devices = devices;
        this.deviceMapper = deviceMapper;
        this.products = products;
        this.presence = presence;
        this.packageService = packageService;
        this.packages = packages;
        this.upgrades = upgrades;
        this.activeUpgrades = activeUpgrades;
        this.downlink = downlink;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
        this.props = props;
        this.fence = fence;
    }

    /**
     * 对一台在线设备发起升级（单台接口）。
     *
     * @param actor 发起人；用户名写入记录快照
     * @return NOTIFIED 状态的升级视图（不含令牌）
     * @throws ApiException 404 设备不存在 / 范围外、404 PACKAGE_NOT_FOUND；400 INVALID_REQUEST（缺包 id、有效期越界）；
     *                      409 DEVICE_RETIRED / DEVICE_DISABLED / DEVICE_OFFLINE / SUB_DEVICE_VIA_GATEWAY / ALREADY_AT_VERSION；
     *                      503 OTA_NOT_CONFIGURED / OTA_DISPATCH_FAILED（升级已作废，可重新发起）
     */
    public UpgradeView issue(AuthPrincipal actor, String deviceKey, IssueRequest req) {
        Long packageId = req == null ? null : req.packageId();
        Integer timeout = req == null ? null : req.timeoutMinutes();
        Attempt a = attempt(actor == null ? null : actor.username(), null, deviceKey, packageId, timeout, null);
        return switch (a.outcome().kind()) {
            case ISSUED -> UpgradeView.of(a.row());
            case OFFLINE -> throw ApiException.legacy(HttpStatus.CONFLICT, "设备不在线，不能发起升级", "DEVICE_OFFLINE");
            case ALREADY_AT_VERSION -> throw ApiException.legacy(HttpStatus.CONFLICT, "设备已是目标版本，无需升级",
                    "ALREADY_AT_VERSION");
            case DISPATCH_FAILED -> throw ApiException.legacy(HttpStatus.SERVICE_UNAVAILABLE,
                    "升级通知下发失败，本次升级已作废，请稍后重新发起", "OTA_DISPATCH_FAILED");
        };
    }

    /**
     * 批量任务发起一次升级（spec 5）。与 {@link #issue} 走同一流程，区别：
     * <ul>
     *   <li>不在线、已是目标版本、下发失败以返回值表达（{@link UpgradeOutcome}），不抛异常；</li>
     *   <li>有效期取 {@code min(now + timeoutMinutes, trackingUntil)}，任务结束后不留仍可下载的升级；</li>
     *   <li>记录写 {@code batch_job_id}，操作人快照为 {@link BatchContext#operatorLabel()}；</li>
     *   <li>事务先经 {@link BatchLeaseFence#hold} 锁任务行确认租约，再锁设备行；租约失效抛
     *       {@link dev.conduit.server.batch.BatchLeaseLostException}（不建记录、不下发）。</li>
     * </ul>
     * 设备不存在 / 范围外、包不存在（404）、已退役 / 停用 / 经网关在线（409）、未配置下载地址（503）、有效期越界（400）仍抛
     * {@link ApiException}。在调用方已设置的租户与授权上下文中执行。
     *
     * @param trackingUntil 任务结果跟踪截止（{@code deadline + tracking-grace}）
     */
    public UpgradeOutcome issueForBatch(BatchContext ctx, String deviceKey, long packageId, int timeoutMinutes,
                                        Instant trackingUntil) {
        return attempt(ctx.operatorLabel(), ctx, deviceKey, packageId, timeoutMinutes, trackingUntil).outcome();
    }

    /**
     * 单台与批量发起的共用流程，见类注释。
     *
     * @param operatorName  写入 created_by_name 的操作人快照
     * @param batch         批量上下文；单台为 null
     * @param timeout       有效期分钟数，null 取缺省 60
     * @param trackingUntil 批量的有效期上限；单台为 null
     */
    private Attempt attempt(String operatorName, BatchContext batch, String deviceKey, Long packageId,
                            Integer timeout, Instant trackingUntil) {
        Device device = devices.require(deviceKey);
        // 字段校验先于状态：缺包 id 不论设备状态都是 400
        if (packageId == null) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "请选择固件包", "INVALID_REQUEST");
        }
        if (!props.downloadConfigured()) {
            throw ApiException.legacy(HttpStatus.SERVICE_UNAVAILABLE,
                    "平台未配置固件下载地址（conduit.ota.download-base-url），不能发起升级", "OTA_NOT_CONFIGURED");
        }
        requireUpgradable(device);
        Optional<Presence> state = presence.get(device.getDeviceKey());
        if (!state.map(Presence::online).orElse(false)) {
            return new Attempt(new UpgradeOutcome(UpgradeOutcome.Kind.OFFLINE, null), null);
        }
        // 子设备经网关在线（V0.4-D spec 8）：本期不支持经网关升级固件；直连在线照常
        if (DownlinkRouter.onlineViaGateway(state)) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "子设备经网关接入，不支持此操作",
                    DownlinkRouter.SUB_DEVICE_VIA_GATEWAY);
        }
        OtaPackage pkg = packageService.findForProduct(device.getProductId(), packageId)
                .orElseThrow(OtaPackageService::packageNotFound);
        if (pkg.getVersion().equals(device.getFirmwareVersion())) {
            return new Attempt(new UpgradeOutcome(UpgradeOutcome.Kind.ALREADY_AT_VERSION, null), null);
        }
        int minutes = timeout == null ? DEFAULT_TIMEOUT_MINUTES : timeout;
        if (minutes < MIN_TIMEOUT_MINUTES || minutes > MAX_TIMEOUT_MINUTES) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST,
                    "升级有效期须在 " + MIN_TIMEOUT_MINUTES + "～" + MAX_TIMEOUT_MINUTES + " 分钟之间", "INVALID_REQUEST");
        }
        String productKey = productKey(device);

        // 截到毫秒：协议里的 ts / expiresAt 是毫秒，库里的 created_at / expires_at 与之严格一致
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Instant expiresAt = now.plus(Duration.ofMinutes(minutes));
        if (trackingUntil != null && trackingUntil.isBefore(expiresAt)) {
            expiresAt = trackingUntil.truncatedTo(ChronoUnit.MILLIS);
        }
        String upgradeId = ID_PREFIX + CommandIds.next().substring(CommandIds.PREFIX.length());
        String token = newToken();
        OffsetDateTime at = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        Instant rowExpiresAt = expiresAt;

        Issued issued = tx.execute(status -> {
            // 批量：先锁任务行确认租约（锁顺序 任务行 → 设备行 → 包行 → 升级行），失效则回滚、不建记录
            fence.hold(batch);
            if (deviceMapper.lockById(device.getId()) == null) {
                throw ApiException.legacyNotFound("设备不存在: " + device.getDeviceKey());
            }
            Device locked = deviceMapper.selectById(device.getId());
            if (locked == null) {
                throw ApiException.legacyNotFound("设备不存在: " + device.getDeviceKey());
            }
            // require 之后状态与版本可能已变：锁内复核
            requireUpgradable(locked);
            // 共享锁与删除包的排他锁互斥：包在此刻仍存在，且提交前不会被删除
            if (packages.lockForShare(pkg.getId()) == null) {
                throw OtaPackageService.packageNotFound();
            }
            if (pkg.getVersion().equals(locked.getFirmwareVersion())) {
                return null;
            }
            Optional<String> superseded = activeUpgrades.end(locked.getId(), OtaUpgrade.CANCELLED,
                    OtaUpgrade.REASON_SUPERSEDED, at);
            OtaUpgrade row = newRow(upgradeId, locked, pkg, operatorName, batch, tokenHash(token), at,
                    OffsetDateTime.ofInstant(rowExpiresAt, ZoneOffset.UTC));
            upgrades.insert(row);
            return new Issued(row, superseded.orElse(null));
        });
        if (issued == null) {
            return new Attempt(new UpgradeOutcome(UpgradeOutcome.Kind.ALREADY_AT_VERSION, null), null);
        }
        if (batch == null) {
            log.info("OTA upgrade issued: id={} deviceKey={} targetVersion={} operator={} superseded={}", upgradeId,
                    device.getDeviceKey(), pkg.getVersion(), operatorName, issued.superseded());
        } else {
            log.info("OTA upgrade issued: id={} deviceKey={} targetVersion={} operator={} batchJobId={} superseded={}",
                    upgradeId, device.getDeviceKey(), pkg.getVersion(), batch.actor().username(), batch.batchJobId(),
                    issued.superseded());
        }

        try {
            downlink.publish(new DownlinkCommand(upgradeId, productKey, device.getDeviceKey(), OTA_TOPIC,
                    payload(upgradeId, pkg, token, now, rowExpiresAt), now.plus(ENTRY_TTL).toEpochMilli(),
                    DownlinkCommand.Kind.OTA));
        } catch (RuntimeException e) {
            // 只记异常类型与消息，不记报文（含令牌）
            log.warn("OTA upgrade dispatch failed, cancelling: id={} deviceKey={} cause={}", upgradeId,
                    device.getDeviceKey(), e.toString());
            cancelUndelivered(device, upgradeId);
            return new Attempt(new UpgradeOutcome(UpgradeOutcome.Kind.DISPATCH_FAILED, upgradeId), issued.row());
        }
        return new Attempt(new UpgradeOutcome(UpgradeOutcome.Kind.ISSUED, upgradeId), issued.row());
    }

    /** 共用流程的内部结果：对外结果与已建记录（未建为 null）。 */
    private record Attempt(UpgradeOutcome outcome, OtaUpgrade row) {
    }

    /** 事务内的产物：已插入的升级与被取代的升级 id。 */
    private record Issued(OtaUpgrade row, String superseded) {
    }

    /**
     * 写流失败后作废本次升级（新事务）：锁设备行，CANCELLED / DISPATCH_FAILED（只改进行中的）。
     * 作废本身失败（数据库不可用）只记 WARN：升级保持 NOTIFIED，由清扫在确认超时后记为 TIMED_OUT(NO_ACK)。
     */
    private void cancelUndelivered(Device device, String upgradeId) {
        try {
            tx.execute(status -> {
                if (deviceMapper.lockById(device.getId()) == null) {
                    return null;
                }
                upgrades.finishActive(upgradeId, OtaUpgrade.CANCELLED, OtaUpgrade.REASON_DISPATCH_FAILED,
                        OffsetDateTime.now(clock));
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("Failed to cancel undelivered OTA upgrade {} of {}, sweeper will time it out: {}", upgradeId,
                    device.getDeviceKey(), e.toString());
        }
    }

    /**
     * 取消一次进行中（NOTIFIED / IN_PROGRESS）的升级：事务内锁设备行，记为 CANCELLED（原因留空）。令牌随之失效（下载 404）；
     * 不撤回设备上已在进行的安装。
     *
     * @return 取消后的升级视图
     * @throws ApiException 404 设备或升级不存在（含范围外、不属于该设备）；409 UPGRADE_STATE_CONFLICT 已结束
     */
    public UpgradeView cancel(AuthPrincipal actor, String deviceKey, String upgradeId) {
        Device device = devices.require(deviceKey);
        OtaUpgrade cancelled = tx.execute(status -> {
            if (deviceMapper.lockById(device.getId()) == null) {
                throw ApiException.legacyNotFound("设备不存在: " + deviceKey);
            }
            OtaUpgrade row = find(device.getId(), upgradeId);
            if (!OtaUpgrade.ACTIVE_STATES.contains(row.getState())) {
                throw stateConflict();
            }
            OffsetDateTime now = OffsetDateTime.now(clock);
            // 设备行已锁，状态不会在读后被取代 / 退役改变；进度与清扫不锁设备行，仍以源状态条件兜底
            if (upgrades.finishActive(upgradeId, OtaUpgrade.CANCELLED, null, now) != 1) {
                throw stateConflict();
            }
            row.setState(OtaUpgrade.CANCELLED);
            row.setReason(null);
            row.setFinishedAt(now);
            return row;
        });
        log.info("OTA upgrade cancelled: id={} deviceKey={} targetVersion={} operator={}", upgradeId, deviceKey,
                cancelled.getTargetVersion(), actor == null ? null : actor.username());
        return UpgradeView.of(cancelled);
    }

    /**
     * 分页列出设备的升级记录，按创建时间倒序（同一时刻按 id 倒序）。设备范围外 404。
     */
    public PageView<UpgradeView> list(String deviceKey, int page, int size) {
        Device device = devices.require(deviceKey);
        Page<OtaUpgrade> result = upgrades.selectPage(new Page<>(page, size),
                new LambdaQueryWrapper<OtaUpgrade>()
                        .eq(OtaUpgrade::getDeviceId, device.getId())
                        .orderByDesc(OtaUpgrade::getCreatedAt)
                        .orderByDesc(OtaUpgrade::getId));
        List<UpgradeView> items = result.getRecords().stream().map(UpgradeView::of).toList();
        return new PageView<>(items, result.getTotal(), page, size);
    }

    /**
     * 令牌的存储形式：UTF-8 字节的 SHA-256 小写十六进制。下载时对请求头里的令牌按同一算法计算后常量时间比较。
     */
    public static String tokenHash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 32 字节随机令牌，Base64URL 无填充（43 字符）。 */
    private static String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 取设备的一条升级；不存在或不属于该设备 404。 */
    private OtaUpgrade find(long deviceId, String upgradeId) {
        OtaUpgrade row = upgrades.selectOne(new LambdaQueryWrapper<OtaUpgrade>()
                .eq(OtaUpgrade::getId, upgradeId)
                .eq(OtaUpgrade::getDeviceId, deviceId));
        if (row == null) {
            throw ApiException.legacyNotFound("升级不存在: " + upgradeId);
        }
        return row;
    }

    private static ApiException stateConflict() {
        return ApiException.legacy(HttpStatus.CONFLICT, "升级已结束，不能取消", "UPGRADE_STATE_CONFLICT");
    }

    /** 已退役 409 DEVICE_RETIRED，非启用 409 DEVICE_DISABLED。 */
    private static void requireUpgradable(Device device) {
        if (Device.RETIRED.equals(device.getStatus())) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "设备已退役，不能升级固件", "DEVICE_RETIRED");
        }
        if (!Device.ENABLED.equals(device.getStatus())) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "设备已停用，不能升级固件", "DEVICE_DISABLED");
        }
    }

    private String productKey(Device device) {
        Product product = products.selectById(device.getProductId());
        if (product == null) {
            throw ApiException.legacyNotFound("产品不存在");
        }
        return product.getProductKey();
    }

    private static OtaUpgrade newRow(String id, Device device, OtaPackage pkg, String operatorName, BatchContext batch,
                                     String tokenHash, OffsetDateTime now, OffsetDateTime expiresAt) {
        OtaUpgrade row = new OtaUpgrade();
        row.setId(id);
        row.setTenantId(device.getTenantId());
        row.setDeviceId(device.getId());
        row.setPackageId(pkg.getId());
        row.setFromVersion(device.getFirmwareVersion());
        row.setTargetVersion(pkg.getVersion());
        row.setState(OtaUpgrade.NOTIFIED);
        row.setBatchJobId(batch == null ? null : batch.batchJobId());
        row.setTokenHash(tokenHash);
        row.setCreatedByName(operatorName);
        row.setCreatedAt(now);
        row.setNotifiedAt(now);
        row.setExpiresAt(expiresAt);
        row.setLateResult(false);
        return row;
    }

    /** 下载地址：{@code download-base-url} 去掉末尾的 {@code /} 后拼下载路径与升级 id。 */
    private String downloadUrl(String upgradeId) {
        String base = props.downloadBaseUrl();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + DOWNLOAD_PATH + upgradeId;
    }

    /**
     * 升级通知报文（spec 4.2）：字段顺序固定为 id、version、url、token、size、sha256、sign、signAlg、ts、expiresAt，
     * 无签名时 sign / signAlg 为 null。含令牌，禁止记日志。
     */
    private String payload(String id, OtaPackage pkg, String token, Instant ts, Instant expiresAt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("version", pkg.getVersion());
        body.put("url", downloadUrl(id));
        body.put("token", token);
        body.put("size", pkg.getSizeBytes());
        body.put("sha256", pkg.getSha256());
        body.put("sign", pkg.getSign());
        body.put("signAlg", pkg.getSignAlg());
        body.put("ts", ts.toEpochMilli());
        body.put("expiresAt", expiresAt.toEpochMilli());
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize OTA payload");
        }
    }
}
