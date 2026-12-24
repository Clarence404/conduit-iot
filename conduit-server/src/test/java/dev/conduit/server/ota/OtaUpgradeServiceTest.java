package dev.conduit.server.ota;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchContext;
import dev.conduit.server.batch.BatchLeaseFence;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.ota.OtaDtos.IssueRequest;
import dev.conduit.server.ota.OtaDtos.UpgradeView;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link OtaUpgradeService} 的单元测试（依赖全部替身）：发起前置检查顺序（spec 4.3）、锁顺序（设备行 → 包行共享锁 → 升级行）、
 * 写流失败作废并 503、批量有效期受任务跟踪截止约束、令牌只以 SHA-256 入库、通知报文字段顺序与下载地址拼接。
 */
class OtaUpgradeServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-04T08:00:00.123456Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    private DeviceService deviceService;
    private DeviceMapper deviceMapper;
    private ProductMapper productMapper;
    private PresenceStore presence;
    private OtaPackageService packageService;
    private OtaPackageMapper packages;
    private OtaUpgradeMapper upgrades;
    private ActiveUpgrades activeUpgrades;
    private DownlinkBus downlink;
    private TransactionTemplate tx;
    private BatchLeaseFence fence;
    private Device device;
    private OtaPackage pkg;
    private final List<OtaUpgrade> inserted = new ArrayList<>();
    private final AuthPrincipal admin = new AuthPrincipal(7L, 1L, "ops-admin", "TENANT_ADMIN");

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        deviceService = mock(DeviceService.class);
        deviceMapper = mock(DeviceMapper.class);
        productMapper = mock(ProductMapper.class);
        presence = mock(PresenceStore.class);
        packageService = mock(OtaPackageService.class);
        packages = mock(OtaPackageMapper.class);
        upgrades = mock(OtaUpgradeMapper.class);
        activeUpgrades = mock(ActiveUpgrades.class);
        downlink = mock(DownlinkBus.class);
        tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        fence = mock(BatchLeaseFence.class);

        device = new Device();
        device.setId(11L);
        device.setTenantId(1L);
        device.setProductId(21L);
        device.setDeviceKey("dk1");
        device.setStatus(Device.ENABLED);
        device.setFirmwareVersion("1.0.0");
        when(deviceService.require("dk1")).thenReturn(device);
        when(deviceMapper.lockById(11L)).thenReturn(11L);
        when(deviceMapper.selectById(11L)).thenReturn(device);
        Product product = new Product();
        product.setId(21L);
        product.setProductKey("pk1");
        when(productMapper.selectById(21L)).thenReturn(product);
        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(true, 1L, "")));

        pkg = new OtaPackage();
        pkg.setId(31L);
        pkg.setTenantId(1L);
        pkg.setProductId(21L);
        pkg.setVersion("1.2.0");
        pkg.setSizeBytes(2048L);
        pkg.setSha256("ab".repeat(32));
        when(packageService.findForProduct(21L, 31L)).thenReturn(Optional.of(pkg));
        when(packages.lockForShare(31L)).thenReturn(31L);
        when(packages.selectById(31L)).thenReturn(pkg);
        when(activeUpgrades.end(anyLong(), anyString(), any(), any())).thenReturn(Optional.empty());
        when(upgrades.insert(any(OtaUpgrade.class))).thenAnswer(inv -> {
            inserted.add(inv.getArgument(0));
            return 1;
        });
        when(downlink.publish(any())).thenReturn("1-0");
    }

    private OtaUpgradeService service(String baseUrl) {
        OtaProperties props = new OtaProperties(baseUrl, Duration.ofMinutes(2), Duration.ofSeconds(10), 500,
                Duration.ofDays(90), OtaProperties.DEFAULT_MAX_PACKAGE_BYTES, Duration.ofHours(24));
        return new OtaUpgradeService(deviceService, deviceMapper, productMapper, presence, packageService, packages,
                upgrades, activeUpgrades, downlink, tx, JSON, Clock.fixed(NOW, ZoneOffset.UTC), props, fence);
    }

    private OtaUpgradeService service() {
        return service("https://iot.example.com/");
    }

    private static void assertCode(Throwable t, HttpStatus status, String code) {
        assertThat(t).isInstanceOf(ApiException.class);
        ApiException e = (ApiException) t;
        assertThat(e.status()).isEqualTo(status);
        assertThat(e.code()).isEqualTo(code);
    }

    private Throwable catchIssue(OtaUpgradeService s, IssueRequest req) {
        return catchThrowable(() -> s.issue(admin, "dk1", req));
    }

    @Test
    void otaRejectedWhenViaGateway() {
        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(true, 1L, "", PresenceStore.viaGateway("gw-1"))));

        assertCode(catchIssue(service(), new IssueRequest(31L, 60)), HttpStatus.CONFLICT, "SUB_DEVICE_VIA_GATEWAY");
        verify(upgrades, never()).insert(any(OtaUpgrade.class));
        verify(downlink, never()).publish(any());
    }

    @Test
    void issueChecksInSpecOrder() {
        IssueRequest ok = new IssueRequest(31L, 60);
        when(deviceService.require("nope")).thenThrow(ApiException.notFound("DEVICE_NOT_FOUND", "named", "nope"));
        assertThatThrownBy(() -> service().issue(admin, "nope", ok))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));

        // 缺包 id：字段校验先于一切状态检查（未配置、退役、离线都排在它之后）
        device.setStatus(Device.RETIRED);
        when(presence.get("dk1")).thenReturn(Optional.empty());
        assertCode(catchIssue(service(""), new IssueRequest(null, 60)), HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        assertCode(catchIssue(service(), null), HttpStatus.BAD_REQUEST, "INVALID_REQUEST");

        // 未配置下载地址：在范围与字段检查之后、退役之前
        assertCode(catchIssue(service(""), ok), HttpStatus.SERVICE_UNAVAILABLE, "OTA_NOT_CONFIGURED");

        assertCode(catchIssue(service(), ok), HttpStatus.CONFLICT, "DEVICE_RETIRED");
        device.setStatus(Device.DISABLED);
        assertCode(catchIssue(service(), ok), HttpStatus.CONFLICT, "DEVICE_DISABLED");
        device.setStatus(Device.ENABLED);
        assertCode(catchIssue(service(), ok), HttpStatus.CONFLICT, "DEVICE_OFFLINE");

        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(true, 1L, "")));
        when(packageService.findForProduct(21L, 99L)).thenReturn(Optional.empty());
        assertCode(catchIssue(service(), new IssueRequest(99L, 3)), HttpStatus.NOT_FOUND, "PACKAGE_NOT_FOUND");

        device.setFirmwareVersion("1.2.0");
        assertCode(catchIssue(service(), new IssueRequest(31L, 3)), HttpStatus.CONFLICT, "ALREADY_AT_VERSION");

        device.setFirmwareVersion("1.0.0");
        assertCode(catchIssue(service(), new IssueRequest(31L, 4)), HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        assertCode(catchIssue(service(), new IssueRequest(31L, 1441)), HttpStatus.BAD_REQUEST, "INVALID_REQUEST");

        verify(upgrades, never()).insert(any(OtaUpgrade.class));
        verify(downlink, never()).publish(any());
    }

    @Test
    void issueLocksDeviceThenPackageThenEndsActiveAndInserts() {
        when(activeUpgrades.end(eq(11L), eq(OtaUpgrade.CANCELLED), eq(OtaUpgrade.REASON_SUPERSEDED), any()))
                .thenReturn(Optional.of("u-old"));

        UpgradeView view = service().issue(admin, "dk1", new IssueRequest(31L, null));

        InOrder order = inOrder(deviceMapper, packages, activeUpgrades, upgrades, downlink);
        order.verify(deviceMapper).lockById(11L);
        order.verify(packages).lockForShare(31L);
        order.verify(activeUpgrades).end(eq(11L), eq(OtaUpgrade.CANCELLED), eq(OtaUpgrade.REASON_SUPERSEDED), any());
        order.verify(upgrades).insert(any(OtaUpgrade.class));
        order.verify(downlink).publish(any());

        assertThat(view.state()).isEqualTo(OtaUpgrade.NOTIFIED);
        assertThat(view.id()).startsWith("u-").hasSize(28);
        assertThat(view.fromVersion()).isEqualTo("1.0.0");
        assertThat(view.targetVersion()).isEqualTo("1.2.0");
        assertThat(view.packageId()).isEqualTo(31L);
        assertThat(view.createdByName()).isEqualTo("ops-admin");
        // 缺省 60 分钟
        OtaUpgrade row = inserted.getFirst();
        OffsetDateTime created = row.getCreatedAt();
        assertThat(row.getNotifiedAt()).isEqualTo(created);
        assertThat(row.getExpiresAt()).isEqualTo(created.plusMinutes(60));
        assertThat(row.getBatchJobId()).isNull();
        assertThat(row.getTenantId()).isEqualTo(1L);
        assertThat(row.getDeviceId()).isEqualTo(11L);
    }

    @Test
    void packageDeletedConcurrentlyIs404() {
        when(packages.lockForShare(31L)).thenReturn(null);

        assertCode(catchIssue(service(), new IssueRequest(31L, 60)), HttpStatus.NOT_FOUND, "PACKAGE_NOT_FOUND");
        verify(upgrades, never()).insert(any(OtaUpgrade.class));
        verify(downlink, never()).publish(any());
    }

    @Test
    void deviceDisabledUnderLockIs409() {
        Device locked = new Device();
        locked.setId(11L);
        locked.setTenantId(1L);
        locked.setProductId(21L);
        locked.setDeviceKey("dk1");
        locked.setStatus(Device.DISABLED);
        when(deviceMapper.selectById(11L)).thenReturn(locked);

        assertCode(catchIssue(service(), new IssueRequest(31L, 60)), HttpStatus.CONFLICT, "DEVICE_DISABLED");
        verify(upgrades, never()).insert(any(OtaUpgrade.class));
    }

    @Test
    void tokenNeverStoredInPlain() throws Exception {
        UpgradeView view = service().issue(admin, "dk1", new IssueRequest(31L, 30));

        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(sent.capture());
        DownlinkCommand c = sent.getValue();
        assertThat(c.kind()).isEqualTo(DownlinkCommand.Kind.OTA);
        assertThat(c.topic()).isEqualTo("down/ota");
        assertThat(c.commandId()).isEqualTo(view.id());
        assertThat(c.productKey()).isEqualTo("pk1");
        assertThat(c.deviceKey()).isEqualTo("dk1");
        assertThat(c.expiresAt()).isEqualTo(NOW.plusSeconds(60).toEpochMilli());

        JsonNode body = JSON.readTree(c.payload());
        List<String> names = new ArrayList<>();
        body.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactly("id", "version", "url", "token", "size", "sha256", "sign", "signAlg", "ts",
                "expiresAt");
        assertThat(body.get("url").asText()).isEqualTo("https://iot.example.com/api/v1/ota/download/" + view.id());
        assertThat(body.get("size").asLong()).isEqualTo(2048L);
        assertThat(body.get("sha256").asText()).isEqualTo(pkg.getSha256());
        assertThat(body.get("sign").isNull()).isTrue();
        long ts = body.get("ts").asLong();
        assertThat(body.get("expiresAt").asLong()).isEqualTo(ts + 30 * 60_000L);

        String token = body.get("token").asText();
        // 32 字节 Base64URL 无填充
        assertThat(token).hasSize(43).doesNotContain("=").doesNotContain("+").doesNotContain("/");
        assertThat(Base64.getUrlDecoder().decode(token)).hasSize(32);
        OtaUpgrade row = inserted.getFirst();
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8)));
        assertThat(row.getTokenHash()).isEqualTo(expected).isNotEqualTo(token);
        assertThat(view.toString()).doesNotContain(token).doesNotContain(expected);
    }

    @Test
    void dispatchFailureCancelsAndThrows503() {
        when(downlink.publish(any())).thenThrow(new RedisConnectionFailureException("down"));
        when(upgrades.finishActive(anyString(), anyString(), any(), any())).thenReturn(1);

        assertCode(catchIssue(service(), new IssueRequest(31L, 60)), HttpStatus.SERVICE_UNAVAILABLE,
                "OTA_DISPATCH_FAILED");
        String id = inserted.getFirst().getId();
        verify(upgrades).finishActive(eq(id), eq(OtaUpgrade.CANCELLED), eq(OtaUpgrade.REASON_DISPATCH_FAILED), any());
    }

    @Test
    void batchExpiryCappedByTracking() {
        AuthPrincipal actor = new AuthPrincipal(7L, 1L, "ops", "TENANT_ADMIN");
        BatchContext ctx = new BatchContext(55L, actor, "owner-1");
        Instant tracking = NOW.plus(Duration.ofMinutes(10));

        UpgradeOutcome outcome = service().issueForBatch(ctx, "dk1", 31L, 60, tracking);

        assertThat(outcome.kind()).isEqualTo(UpgradeOutcome.Kind.ISSUED);
        OtaUpgrade row = inserted.getFirst();
        assertThat(outcome.upgradeId()).isEqualTo(row.getId());
        assertThat(row.getExpiresAt().toInstant()).isEqualTo(tracking.truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
        assertThat(row.getBatchJobId()).isEqualTo(55L);
        assertThat(row.getCreatedByName()).isEqualTo(ctx.operatorLabel());
        InOrder order = inOrder(fence, deviceMapper);
        order.verify(fence).hold(ctx);
        order.verify(deviceMapper).lockById(11L);

        // 跟踪截止晚于超时：按超时
        inserted.clear();
        service().issueForBatch(ctx, "dk1", 31L, 5, NOW.plus(Duration.ofHours(5)));
        OtaUpgrade second = inserted.getFirst();
        assertThat(second.getExpiresAt()).isEqualTo(second.getCreatedAt().plusMinutes(5));
    }

    @Test
    void batchOfflineAndAlreadyAtVersionAreOutcomes() {
        BatchContext ctx = new BatchContext(55L, admin);
        when(presence.get("dk1")).thenReturn(Optional.empty());
        assertThat(service().issueForBatch(ctx, "dk1", 31L, 60, NOW.plusSeconds(3600)).kind())
                .isEqualTo(UpgradeOutcome.Kind.OFFLINE);

        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(true, 1L, "")));
        device.setFirmwareVersion("1.2.0");
        assertThat(service().issueForBatch(ctx, "dk1", 31L, 60, NOW.plusSeconds(3600)).kind())
                .isEqualTo(UpgradeOutcome.Kind.ALREADY_AT_VERSION);

        device.setFirmwareVersion(null);
        when(downlink.publish(any())).thenThrow(new RedisConnectionFailureException("down"));
        UpgradeOutcome failed = service().issueForBatch(ctx, "dk1", 31L, 60, NOW.plusSeconds(3600));
        assertThat(failed.kind()).isEqualTo(UpgradeOutcome.Kind.DISPATCH_FAILED);
        assertThat(failed.upgradeId()).isEqualTo(inserted.getFirst().getId());

        device.setStatus(Device.RETIRED);
        assertCode(catchThrowable(() -> service().issueForBatch(ctx, "dk1", 31L, 60, NOW.plusSeconds(3600))),
                HttpStatus.CONFLICT, "DEVICE_RETIRED");
    }

    @Test
    void unreportedVersionCanUpgrade() {
        device.setFirmwareVersion(null);
        UpgradeView view = service().issue(admin, "dk1", new IssueRequest(31L, 60));
        assertThat(view.fromVersion()).isNull();
        assertThat(view.state()).isEqualTo(OtaUpgrade.NOTIFIED);
    }
}
