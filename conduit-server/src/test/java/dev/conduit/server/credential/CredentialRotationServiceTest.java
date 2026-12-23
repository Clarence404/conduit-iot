package dev.conduit.server.credential;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchContext;
import dev.conduit.server.batch.BatchLeaseFence;
import dev.conduit.server.credential.CredentialDtos.RotationView;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.security.KeyGenerator;
import dev.conduit.server.security.SecretHasher;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link CredentialRotationService} 的单元测试（依赖全部替身，加密与哈希用真实实现）：发起前置检查顺序、
 * 提交后先清身份缓存再写下行流、写流失败作废轮换并 503、批量发起的有效期受任务跟踪截止约束。
 */
class CredentialRotationServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-04T08:00:00.123456Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    private DeviceService deviceService;
    private DeviceMapper deviceMapper;
    private ProductMapper productMapper;
    private PresenceStore presence;
    private CredentialRotationMapper rotations;
    private ActiveRotations activeRotations;
    private DeviceIdentityCache identityCache;
    private DownlinkBus downlink;
    private TransactionTemplate tx;
    private BatchLeaseFence fence;
    private CredentialRotationService service;
    private Device device;
    private final SecretHasher hasher = new SecretHasher();
    private final AuthPrincipal admin = new AuthPrincipal(7L, 1L, "ops-admin", "TENANT_ADMIN");

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        deviceService = mock(DeviceService.class);
        deviceMapper = mock(DeviceMapper.class);
        productMapper = mock(ProductMapper.class);
        presence = mock(PresenceStore.class);
        rotations = mock(CredentialRotationMapper.class);
        activeRotations = mock(ActiveRotations.class);
        identityCache = mock(DeviceIdentityCache.class);
        downlink = mock(DownlinkBus.class);
        tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        fence = mock(BatchLeaseFence.class);
        service = new CredentialRotationService(deviceService, deviceMapper, productMapper, presence, rotations,
                activeRotations, new KeyGenerator(), hasher, new CredentialCipher(), identityCache, downlink, tx, JSON,
                Clock.fixed(NOW, ZoneOffset.UTC), CredentialProperties.defaults(), fence);

        device = new Device();
        device.setId(11L);
        device.setTenantId(1L);
        device.setProductId(21L);
        device.setDeviceKey("dk1");
        device.setStatus(Device.ENABLED);
        device.setSecretSalt("0011");
        device.setSecretHash(hasher.hash("old-secret", "0011"));
        when(deviceService.require("dk1")).thenReturn(device);
        when(deviceMapper.lockById(11L)).thenReturn(11L);
        when(deviceMapper.selectById(11L)).thenReturn(device);
        Product product = new Product();
        product.setId(21L);
        product.setProductKey("pk1");
        when(productMapper.selectById(21L)).thenReturn(product);
        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(true, 1L, "")));
        when(activeRotations.end(anyLong(), anyString(), any(), any())).thenReturn(Optional.empty());
        when(rotations.setPending(anyLong(), anyString(), anyString(), anyString())).thenReturn(1);
        when(downlink.publish(any())).thenReturn("1-0");
    }

    private static void assertCode(Throwable t, HttpStatus status, String code) {
        assertThat(t).isInstanceOf(ApiException.class);
        ApiException e = (ApiException) t;
        assertThat(e.status()).isEqualTo(status);
        assertThat(e.code()).isEqualTo(code);
    }

    @Test
    void rotationRejectedWhenViaGateway() {
        // 子设备经网关在线：409 SUB_DEVICE_VIA_GATEWAY（在离线检查之后），不建记录、不下发；批量同样抛出（执行器记 SKIPPED）
        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(true, 1L, "", PresenceStore.viaGateway("gw-1"))));

        Throwable t = catchThrowable(() -> service.issue(admin, "dk1"));

        assertCode(t, HttpStatus.CONFLICT, "SUB_DEVICE_VIA_GATEWAY");
        assertThat(((ApiException) t).messageKey()).isEqualTo("error.SUB_DEVICE_VIA_GATEWAY");
        verify(rotations, never()).insert(any(CredentialRotation.class));
        verify(downlink, never()).publish(any());
        // 经网关的在线记录已离线：仍是 DEVICE_OFFLINE
        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(false, 1L, "", PresenceStore.viaGateway("gw-1"))));
        assertCode(catchThrowable(() -> service.issue(admin, "dk1")), HttpStatus.CONFLICT, "DEVICE_OFFLINE");
    }

    @Test
    void issueChecksScopeThenRetiredThenDisabledThenOffline() {
        when(deviceService.require("nope")).thenThrow(ApiException.notFound("DEVICE_NOT_FOUND", "named", "nope"));
        assertThatThrownBy(() -> service.issue(admin, "nope"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));

        // 已退役先于停用与离线（退役设备的在线状态已被删除）
        device.setStatus(Device.RETIRED);
        when(presence.get("dk1")).thenReturn(Optional.empty());
        assertCode(catchIssue(), HttpStatus.CONFLICT, "DEVICE_RETIRED");

        // 停用先于离线
        device.setStatus(Device.DISABLED);
        assertCode(catchIssue(), HttpStatus.CONFLICT, "DEVICE_DISABLED");

        device.setStatus(Device.ENABLED);
        assertCode(catchIssue(), HttpStatus.CONFLICT, "DEVICE_OFFLINE");
        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(false, 1L, "")));
        assertCode(catchIssue(), HttpStatus.CONFLICT, "DEVICE_OFFLINE");

        verifyNoInteractions(tx, downlink, rotations, identityCache);
    }

    private Throwable catchIssue() {
        try {
            service.issue(admin, "dk1");
        } catch (RuntimeException e) {
            return e;
        }
        throw new AssertionError("expected failure");
    }

    @Test
    void evictsCacheBeforePublishing() throws Exception {
        RotationView view = service.issue(admin, "dk1");

        InOrder order = inOrder(deviceMapper, activeRotations, rotations, identityCache, downlink);
        order.verify(deviceMapper).lockById(11L);
        order.verify(activeRotations).end(eq(11L), eq(CredentialRotation.SUPERSEDED), isNull(), any());
        order.verify(rotations).setPending(eq(11L), anyString(), anyString(), eq(view.id()));
        ArgumentCaptor<CredentialRotation> row = ArgumentCaptor.forClass(CredentialRotation.class);
        order.verify(rotations).insert(row.capture());
        order.verify(identityCache).evict("dk1");
        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        order.verify(downlink).publish(sent.capture());

        CredentialRotation r = row.getValue();
        assertThat(r.getId()).matches("^r-[0-9A-HJKMNP-TV-Z]{26}$").isEqualTo(view.id());
        assertThat(r.getState()).isEqualTo(CredentialRotation.PENDING);
        assertThat(r.getTenantId()).isEqualTo(1L);
        assertThat(r.getDeviceId()).isEqualTo(11L);
        assertThat(r.getCreatedByName()).isEqualTo("ops-admin");
        assertThat(r.getBatchJobId()).isNull();
        assertThat(r.getExpiresAt().toInstant()).isEqualTo(Instant.parse("2026-12-05T08:00:00.123Z"));
        assertThat(view.state()).isEqualTo("PENDING");

        DownlinkCommand c = sent.getValue();
        assertThat(c.kind()).isEqualTo(DownlinkCommand.Kind.CREDENTIAL);
        assertThat(c.topic()).isEqualTo("down/credential");
        assertThat(c.commandId()).isEqualTo(r.getId());
        assertThat(c.productKey()).isEqualTo("pk1");
        assertThat(c.expiresAt()).isEqualTo(Instant.parse("2026-12-04T08:01:00.123Z").toEpochMilli());
        JsonNode body = JSON.readTree(c.payload());
        List<String> fields = new ArrayList<>();
        body.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactly("id", "alg", "salt", "nonce", "ciphertext", "ts", "expiresAt");
        assertThat(body.get("id").asText()).isEqualTo(r.getId());
        assertThat(body.get("alg").asText()).isEqualTo("A256GCM-SHA256-v1");
        assertThat(body.get("salt").asText()).isEqualTo("0011");
        assertThat(body.get("ts").asLong()).isEqualTo(Instant.parse("2026-12-04T08:00:00.123Z").toEpochMilli());
        assertThat(body.get("expiresAt").asLong()).isEqualTo(r.getExpiresAt().toInstant().toEpochMilli());
        // 报文不含当前密钥的哈希
        assertThat(c.payload()).doesNotContain(device.getSecretHash());
    }

    @Test
    void dispatchFailureCancelsAndThrows503() {
        doThrow(new RedisConnectionFailureException("down")).when(downlink).publish(any());

        Throwable t = catchIssue();

        assertCode(t, HttpStatus.SERVICE_UNAVAILABLE, "CREDENTIAL_DISPATCH_FAILED");
        ArgumentCaptor<CredentialRotation> row = ArgumentCaptor.forClass(CredentialRotation.class);
        verify(rotations).insert(row.capture());
        String id = row.getValue().getId();
        InOrder order = inOrder(deviceMapper, rotations);
        order.verify(deviceMapper).lockById(11L);
        order.verify(rotations).finish(eq(id), eq(CredentialRotation.CANCELLED),
                eq(CredentialRotation.REASON_DISPATCH_FAILED), any());
        order.verify(rotations).clearPendingIfRotation(11L, id);
    }

    @Test
    void cacheEvictionFailureIsTreatedAsDispatchFailure() {
        doThrow(new RedisConnectionFailureException("down")).when(identityCache).evict("dk1");

        assertCode(catchIssue(), HttpStatus.SERVICE_UNAVAILABLE, "CREDENTIAL_DISPATCH_FAILED");
        verify(downlink, never()).publish(any());
        verify(rotations).finish(anyString(), eq(CredentialRotation.CANCELLED),
                eq(CredentialRotation.REASON_DISPATCH_FAILED), any());
    }

    @Test
    void batchExpiryCappedByTracking() {
        BatchContext ctx = new BatchContext(42L, admin, "owner-1");
        Instant trackingUntil = NOW.plus(Duration.ofHours(1));

        RotationOutcome outcome = service.issueForBatch(ctx, "dk1", trackingUntil);

        assertThat(outcome.kind()).isEqualTo(RotationOutcome.Kind.ISSUED);
        InOrder order = inOrder(fence, deviceMapper, rotations);
        order.verify(fence).hold(ctx);
        order.verify(deviceMapper).lockById(11L);
        ArgumentCaptor<CredentialRotation> row = ArgumentCaptor.forClass(CredentialRotation.class);
        order.verify(rotations).insert(row.capture());
        CredentialRotation r = row.getValue();
        assertThat(outcome.rotationId()).isEqualTo(r.getId());
        assertThat(r.getExpiresAt().toInstant()).isEqualTo(trackingUntil);
        assertThat(r.getBatchJobId()).isEqualTo(42L);
        assertThat(r.getCreatedByName()).isEqualTo(ctx.operatorLabel());

        // 跟踪截止晚于 24 小时：取 rotation-ttl
        RotationOutcome later = service.issueForBatch(ctx, "dk1", NOW.plus(Duration.ofDays(3)));
        verify(rotations, org.mockito.Mockito.times(2)).insert(row.capture());
        assertThat(row.getValue().getExpiresAt().toInstant()).isEqualTo(Instant.parse("2026-12-05T08:00:00.123Z"));
        assertThat(later.kind()).isEqualTo(RotationOutcome.Kind.ISSUED);
    }

    @Test
    void batchOfflineAndDispatchFailureAreOutcomes() {
        BatchContext ctx = new BatchContext(42L, admin, "owner-1");
        when(presence.get("dk1")).thenReturn(Optional.empty());
        assertThat(service.issueForBatch(ctx, "dk1", NOW.plusSeconds(3600)).kind())
                .isEqualTo(RotationOutcome.Kind.OFFLINE);
        verifyNoInteractions(tx);

        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(true, 1L, "")));
        doThrow(new RedisConnectionFailureException("down")).when(downlink).publish(any());
        RotationOutcome failed = service.issueForBatch(ctx, "dk1", NOW.plusSeconds(3600));
        assertThat(failed.kind()).isEqualTo(RotationOutcome.Kind.DISPATCH_FAILED);
        assertThat(failed.rotationId()).startsWith("r-");

        device.setStatus(Device.RETIRED);
        assertThatThrownBy(() -> service.issueForBatch(ctx, "dk1", NOW.plusSeconds(3600)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("DEVICE_RETIRED"));
    }

    @Test
    void statusChangedUnderLockIsRejected() {
        Device locked = new Device();
        locked.setId(11L);
        locked.setTenantId(1L);
        locked.setDeviceKey("dk1");
        locked.setStatus(Device.DISABLED);
        when(deviceMapper.selectById(11L)).thenReturn(locked);

        assertCode(catchIssue(), HttpStatus.CONFLICT, "DEVICE_DISABLED");
        verify(rotations, never()).insert(any(CredentialRotation.class));
        verifyNoInteractions(downlink);
    }

    @Test
    void cancelOnlyActiveRotations() {
        CredentialRotation done = new CredentialRotation();
        done.setId("r-1");
        done.setDeviceId(11L);
        done.setState(CredentialRotation.COMPLETED);
        when(rotations.selectOne(any())).thenReturn(done);

        assertThatThrownBy(() -> service.cancel(admin, "dk1", "r-1"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.code()).isEqualTo("ROTATION_STATE_CONFLICT");
                });
        verify(rotations, never()).finish(anyString(), anyString(), any(), any());

        CredentialRotation active = new CredentialRotation();
        active.setId("r-2");
        active.setDeviceId(11L);
        active.setState(CredentialRotation.ACKED);
        when(rotations.selectOne(any())).thenReturn(active);
        when(rotations.finish(eq("r-2"), eq(CredentialRotation.CANCELLED), isNull(), any())).thenReturn(1);

        service.cancel(admin, "dk1", "r-2");

        InOrder order = inOrder(deviceMapper, rotations, identityCache);
        order.verify(deviceMapper).lockById(11L);
        order.verify(rotations).finish(eq("r-2"), eq(CredentialRotation.CANCELLED), isNull(), any());
        order.verify(rotations).clearPendingIfRotation(11L, "r-2");
        order.verify(identityCache).evict("dk1");
    }
}
