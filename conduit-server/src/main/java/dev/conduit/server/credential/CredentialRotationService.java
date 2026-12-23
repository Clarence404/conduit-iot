package dev.conduit.server.credential;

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
import dev.conduit.server.credential.CredentialCipher.Envelope;
import dev.conduit.server.credential.CredentialDtos.RotationView;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.device.gateway.DownlinkRouter;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.security.KeyGenerator;
import dev.conduit.server.security.SecretHasher;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 在线轮换密钥的发起、取消与查询（V0.4-B spec 4.5、4.6）。
 * <p>设备一律经 {@link DeviceService#require} 取得（租户与项目 / 站点范围过滤，范围外 404），再按 device_id 读写轮换。
 * <p><b>发起</b>：范围 404 → 已退役 409 DEVICE_RETIRED → 停用 409 DEVICE_DISABLED → 不在线 409 DEVICE_OFFLINE →
 * 经网关在线 409 SUB_DEVICE_VIA_GATEWAY（V0.4-D，批量同样抛出，执行器记 SKIPPED）→
 * 事务内（批量时先经租约栅栏锁任务行）锁设备行并复核状态、把原有进行中的轮换记为 SUPERSEDED、写待生效列、插入 PENDING →
 * 提交后<b>先清身份缓存、再写下行流</b>（否则设备用新密钥重连时会被缓存里没有待生效密钥的旧条目拒绝）。
 * 平台不保存新密钥明文、无法重发：清缓存或写流失败时在新事务里把该轮换作废（CANCELLED / DISPATCH_FAILED，
 * 待生效列仍属于它时清空），单台接口返回 503 CREDENTIAL_DISPATCH_FAILED。
 * <p>锁顺序：任务行 → 设备行 → 轮换行。事务提交（{@code execute} 正常返回）之后才同步写下行流，使接口如实反映写流结果
 * （同 {@code CommandService}）。
 * <p>日志：发起、取消各一行 INFO（轮换 id、设备、操作人）；绝不记录新密钥、哈希、盐、nonce、密文或下发报文。
 */
@Service
public class CredentialRotationService {

    private static final Logger log = LoggerFactory.getLogger(CredentialRotationService.class);

    /** 下行 topic 后缀，transport 拼为 {@code conduit/{pk}/{dk}/down/credential}。 */
    static final String CREDENTIAL_TOPIC = "down/credential";
    /** 轮换 id 前缀（同时是协议中的 id 与下行条目 id）。 */
    static final String ID_PREFIX = "r-";
    /** 下行条目的 MQTT 消息过期时长（spec 4.3）；轮换本身的有效期另见 expires_at。 */
    static final Duration ENTRY_TTL = Duration.ofSeconds(60);

    private final DeviceService devices;
    private final DeviceMapper deviceMapper;
    private final ProductMapper products;
    private final PresenceStore presence;
    private final CredentialRotationMapper rotations;
    private final ActiveRotations activeRotations;
    private final KeyGenerator keys;
    private final SecretHasher hasher;
    private final CredentialCipher cipher;
    private final DeviceIdentityCache identityCache;
    private final DownlinkBus downlink;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;
    private final CredentialProperties props;
    private final BatchLeaseFence fence;

    public CredentialRotationService(DeviceService devices, DeviceMapper deviceMapper, ProductMapper products,
                                     PresenceStore presence, CredentialRotationMapper rotations,
                                     ActiveRotations activeRotations, KeyGenerator keys, SecretHasher hasher,
                                     CredentialCipher cipher, DeviceIdentityCache identityCache, DownlinkBus downlink,
                                     TransactionTemplate tx, ObjectMapper json, Clock clock,
                                     CredentialProperties props, BatchLeaseFence fence) {
        this.devices = devices;
        this.deviceMapper = deviceMapper;
        this.products = products;
        this.presence = presence;
        this.rotations = rotations;
        this.activeRotations = activeRotations;
        this.keys = keys;
        this.hasher = hasher;
        this.cipher = cipher;
        this.identityCache = identityCache;
        this.downlink = downlink;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
        this.props = props;
        this.fence = fence;
    }

    /**
     * 对一台在线设备发起在线轮换（单台接口，有效期 {@code rotation-ttl}）。
     *
     * @param actor 发起人；用户名写入记录快照
     * @return PENDING 状态的轮换视图（不含任何密钥材料）
     * @throws ApiException 404 设备不存在 / 范围外；409 DEVICE_RETIRED / DEVICE_DISABLED / DEVICE_OFFLINE / SUB_DEVICE_VIA_GATEWAY；
     *                      503 CREDENTIAL_DISPATCH_FAILED（轮换已作废，可重新发起）
     */
    public RotationView issue(AuthPrincipal actor, String deviceKey) {
        Attempt a = attempt(actor.username(), null, deviceKey, null);
        return switch (a.outcome().kind()) {
            case ISSUED -> RotationView.of(a.row());
            case OFFLINE -> throw ApiException.legacy(HttpStatus.CONFLICT, "设备不在线，不能在线轮换密钥", "DEVICE_OFFLINE");
            case DISPATCH_FAILED -> throw ApiException.legacy(HttpStatus.SERVICE_UNAVAILABLE,
                    "轮换下发失败，本次轮换已作废，请稍后重新发起", "CREDENTIAL_DISPATCH_FAILED");
        };
    }

    /**
     * 批量任务发起一次轮换（spec 4.6）。与 {@link #issue} 走同一流程，区别：
     * <ul>
     *   <li>不在线、下发失败以返回值表达（{@link RotationOutcome}），不抛异常；</li>
     *   <li>有效期取 {@code min(now + rotation-ttl, trackingUntil)}，任务结束后不留悬空的待生效密钥；</li>
     *   <li>记录写 {@code batch_job_id}，操作人快照为 {@link BatchContext#operatorLabel()}；</li>
     *   <li>事务先经 {@link BatchLeaseFence#hold} 锁任务行确认租约，再锁设备行；租约失效抛
     *       {@link dev.conduit.server.batch.BatchLeaseLostException}（不建记录、不下发）。</li>
     * </ul>
     * 设备不存在 / 范围外（404）、已退役（409 DEVICE_RETIRED）、停用（409 DEVICE_DISABLED）、经网关在线（409 SUB_DEVICE_VIA_GATEWAY）
     * 仍抛 {@link ApiException}。
     * 在调用方已设置的租户与授权上下文中执行。
     *
     * @param trackingUntil 任务结果跟踪截止（{@code deadline + tracking-grace}）
     */
    public RotationOutcome issueForBatch(BatchContext ctx, String deviceKey, Instant trackingUntil) {
        return attempt(ctx.operatorLabel(), ctx, deviceKey, trackingUntil).outcome();
    }

    /**
     * 单台与批量发起的共用流程，见类注释。
     *
     * @param operatorName  写入 created_by_name 的操作人快照
     * @param batch         批量上下文；单台为 null
     * @param trackingUntil 批量的有效期上限；单台为 null
     */
    private Attempt attempt(String operatorName, BatchContext batch, String deviceKey, Instant trackingUntil) {
        Device device = devices.require(deviceKey);
        requireRotatable(device);
        Optional<Presence> state = presence.get(device.getDeviceKey());
        if (!state.map(Presence::online).orElse(false)) {
            return new Attempt(new RotationOutcome(RotationOutcome.Kind.OFFLINE, null), null);
        }
        // 子设备经网关在线（V0.4-D spec 8）：本期不支持经网关轮换密钥；直连在线照常
        if (DownlinkRouter.onlineViaGateway(state)) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "子设备经网关接入，不支持此操作",
                    DownlinkRouter.SUB_DEVICE_VIA_GATEWAY);
        }
        String productKey = productKey(device);

        // 截到毫秒：协议里的 ts / expiresAt 是毫秒，库里的 created_at / expires_at 与之严格一致
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Instant expiresAt = now.plus(props.rotationTtl());
        if (trackingUntil != null && trackingUntil.isBefore(expiresAt)) {
            expiresAt = trackingUntil;
        }
        String rotationId = ID_PREFIX + CommandIds.next().substring(CommandIds.PREFIX.length());
        String newSecret = keys.deviceSecret();
        String newSalt = hasher.newSalt();
        CredentialRotation row = newRow(rotationId, device, operatorName, batch, now, expiresAt);
        OffsetDateTime at = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        Instant rowExpiresAt = expiresAt;

        Issued issued = tx.execute(status -> {
            // 批量：先锁任务行确认租约（锁顺序 任务行 → 设备行 → 轮换行），失效则回滚、不建记录
            fence.hold(batch);
            if (deviceMapper.lockById(device.getId()) == null) {
                throw ApiException.legacyNotFound("设备不存在: " + device.getDeviceKey());
            }
            Device locked = deviceMapper.selectById(device.getId());
            if (locked == null) {
                throw ApiException.legacyNotFound("设备不存在: " + device.getDeviceKey());
            }
            // require 之后状态可能已变：锁内复核
            requireRotatable(locked);
            Optional<String> superseded = activeRotations.end(locked.getId(), CredentialRotation.SUPERSEDED, null, at);
            rotations.setPending(locked.getId(), hasher.hash(newSecret, newSalt), newSalt, rotationId);
            rotations.insert(row);
            // 用锁内读到的当前密钥哈希派生加密密钥；盐随报文下发，设备据此由旧明文密钥算出同一哈希
            Envelope envelope = cipher.encrypt(locked.getSecretHash(), locked.getDeviceKey(), rotationId, newSecret);
            return new Issued(payload(rotationId, locked.getSecretSalt(), envelope, now, rowExpiresAt),
                    superseded.orElse(null));
        });
        if (batch == null) {
            log.info("Credential rotation issued: id={} deviceKey={} operator={} superseded={}", rotationId,
                    device.getDeviceKey(), operatorName, issued.superseded());
        } else {
            log.info("Credential rotation issued: id={} deviceKey={} operator={} batchJobId={} superseded={}",
                    rotationId, device.getDeviceKey(), batch.actor().username(), batch.batchJobId(),
                    issued.superseded());
        }

        try {
            // 先清缓存：设备收到后用新密钥重连时，鉴权必须已能看到待生效密钥
            identityCache.evict(device.getDeviceKey());
            downlink.publish(new DownlinkCommand(rotationId, productKey, device.getDeviceKey(), CREDENTIAL_TOPIC,
                    issued.payload(), now.plus(ENTRY_TTL).toEpochMilli(), DownlinkCommand.Kind.CREDENTIAL));
        } catch (RuntimeException e) {
            // 只记异常类型与消息，不记报文
            log.warn("Credential rotation dispatch failed, cancelling: id={} deviceKey={} cause={}", rotationId,
                    device.getDeviceKey(), e.toString());
            cancelUndelivered(device, rotationId);
            return new Attempt(new RotationOutcome(RotationOutcome.Kind.DISPATCH_FAILED, rotationId), row);
        }
        return new Attempt(new RotationOutcome(RotationOutcome.Kind.ISSUED, rotationId), row);
    }

    /** 共用流程的内部结果：对外结果与已建记录（未建为 null）。 */
    private record Attempt(RotationOutcome outcome, CredentialRotation row) {
    }

    /** 事务内的产物：下发报文（含密文，禁止记日志）与被取代的轮换 id。 */
    private record Issued(String payload, String superseded) {
    }

    /**
     * 写流失败后作废本次轮换（新事务）：锁设备行，CANCELLED / DISPATCH_FAILED（只改进行中的），待生效列仍属于它时清空；
     * 提交后尽力清缓存。作废本身失败（数据库不可用）只记 WARN：轮换保持 PENDING，由清扫在确认超时后过期。
     */
    private void cancelUndelivered(Device device, String rotationId) {
        try {
            tx.execute(status -> {
                if (deviceMapper.lockById(device.getId()) == null) {
                    return null;
                }
                rotations.finish(rotationId, CredentialRotation.CANCELLED, CredentialRotation.REASON_DISPATCH_FAILED,
                        OffsetDateTime.now(clock));
                rotations.clearPendingIfRotation(device.getId(), rotationId);
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("Failed to cancel undelivered rotation {} of {}, sweeper will expire it: {}", rotationId,
                    device.getDeviceKey(), e.toString());
            return;
        }
        evictQuietly(device.getDeviceKey());
    }

    /**
     * 取消一次进行中（PENDING / ACKED）的轮换：事务内锁设备行，记为 CANCELLED、待生效列仍属于它时清空；提交后清身份缓存。
     *
     * @return 取消后的轮换视图
     * @throws ApiException 404 设备或轮换不存在（含范围外、不属于该设备）；409 ROTATION_STATE_CONFLICT 已结束
     */
    public RotationView cancel(AuthPrincipal actor, String deviceKey, String rotationId) {
        Device device = devices.require(deviceKey);
        CredentialRotation cancelled = tx.execute(status -> {
            if (deviceMapper.lockById(device.getId()) == null) {
                throw ApiException.legacyNotFound("设备不存在: " + deviceKey);
            }
            CredentialRotation row = find(device.getId(), rotationId);
            if (!CredentialRotation.ACTIVE_STATES.contains(row.getState())) {
                throw ApiException.legacy(HttpStatus.CONFLICT, "轮换已结束，不能取消", "ROTATION_STATE_CONFLICT");
            }
            OffsetDateTime now = OffsetDateTime.now(clock);
            // 设备行已锁，状态不会在读后改变；仍带源状态条件
            if (rotations.finish(rotationId, CredentialRotation.CANCELLED, null, now) != 1) {
                throw ApiException.legacy(HttpStatus.CONFLICT, "轮换已结束，不能取消", "ROTATION_STATE_CONFLICT");
            }
            rotations.clearPendingIfRotation(device.getId(), rotationId);
            row.setState(CredentialRotation.CANCELLED);
            row.setCompletedAt(now);
            return row;
        });
        evictQuietly(deviceKey);
        log.info("Credential rotation cancelled: id={} deviceKey={} operator={}", rotationId, deviceKey,
                actor == null ? null : actor.username());
        return RotationView.of(cancelled);
    }

    /**
     * 分页列出设备的轮换记录，按创建时间倒序（同一时刻按 id 倒序）。设备范围外 404。
     */
    public PageView<RotationView> list(String deviceKey, int page, int size) {
        Device device = devices.require(deviceKey);
        Page<CredentialRotation> result = rotations.selectPage(new Page<>(page, size),
                new LambdaQueryWrapper<CredentialRotation>()
                        .eq(CredentialRotation::getDeviceId, device.getId())
                        .orderByDesc(CredentialRotation::getCreatedAt)
                        .orderByDesc(CredentialRotation::getId));
        List<RotationView> items = result.getRecords().stream().map(RotationView::of).toList();
        return new PageView<>(items, result.getTotal(), page, size);
    }

    /** 取设备的一条轮换；不存在或不属于该设备 404。 */
    private CredentialRotation find(long deviceId, String rotationId) {
        CredentialRotation row = rotations.selectOne(new LambdaQueryWrapper<CredentialRotation>()
                .eq(CredentialRotation::getId, rotationId)
                .eq(CredentialRotation::getDeviceId, deviceId));
        if (row == null) {
            throw ApiException.legacyNotFound("轮换不存在: " + rotationId);
        }
        return row;
    }

    /** 已退役 409 DEVICE_RETIRED，非启用 409 DEVICE_DISABLED。 */
    private static void requireRotatable(Device device) {
        if (Device.RETIRED.equals(device.getStatus())) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "设备已退役，不能轮换密钥", "DEVICE_RETIRED");
        }
        if (!Device.ENABLED.equals(device.getStatus())) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "设备已停用，不能轮换密钥", "DEVICE_DISABLED");
        }
    }

    private void evictQuietly(String deviceKey) {
        try {
            identityCache.evict(deviceKey);
        } catch (RuntimeException e) {
            // 缓存过时不会误放行：提升路径锁库复核，待生效列已清空时拒绝并清缓存
            log.warn("Failed to evict identity cache for {}: {}", deviceKey, e.toString());
        }
    }

    private String productKey(Device device) {
        Product product = products.selectById(device.getProductId());
        if (product == null) {
            throw ApiException.legacyNotFound("产品不存在");
        }
        return product.getProductKey();
    }

    private static CredentialRotation newRow(String id, Device device, String operatorName, BatchContext batch,
                                             Instant now, Instant expiresAt) {
        CredentialRotation row = new CredentialRotation();
        row.setId(id);
        row.setTenantId(device.getTenantId());
        row.setDeviceId(device.getId());
        row.setState(CredentialRotation.PENDING);
        row.setBatchJobId(batch == null ? null : batch.batchJobId());
        row.setCreatedByName(operatorName);
        row.setCreatedAt(OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        row.setExpiresAt(OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
        return row;
    }

    /** 下发报文（spec 4.3）：字段顺序固定为 id、alg、salt、nonce、ciphertext、ts、expiresAt。 */
    private String payload(String id, String salt, Envelope envelope, Instant ts, Instant expiresAt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("alg", CredentialCipher.ALG);
        body.put("salt", salt);
        body.put("nonce", envelope.nonce());
        body.put("ciphertext", envelope.ciphertext());
        body.put("ts", ts.toEpochMilli());
        body.put("expiresAt", expiresAt.toEpochMilli());
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize credential payload");
        }
    }
}
