package dev.conduit.server.batch;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.AuthorizedScope;
import dev.conduit.server.authorization.PermissionCatalog;
import dev.conduit.server.batch.BatchJobDtos.CreateBatchJobRequest;
import dev.conduit.server.command.CommandService;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.organization.Asset;
import dev.conduit.server.ota.OtaPackage;
import dev.conduit.server.ota.OtaPackageService;
import dev.conduit.server.ota.OtaProperties;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.product.ProductService;
import dev.conduit.server.shadow.ShadowService;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link BatchJobService} 与圈选 / 范围辅助的单元测试：字段校验与默认值、载荷错误码、任务范围判断、
 * 资产子树与重试状态、取消的两条路径（无执行者由接口收尾、有执行者只改状态）及状态冲突。
 */
class BatchJobServiceTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-03T08:00:00Z");

    private BatchJobMapper jobs;
    private BatchJobItemMapper items;
    private ShadowService shadows;
    private CommandService commands;
    private ProductService productService;
    private OtaPackageService packages;
    private BatchJobService service;
    private final AuthPrincipal admin = new AuthPrincipal(7L, 1L, "ops-admin", "TENANT_ADMIN");

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        jobs = mock(BatchJobMapper.class);
        items = mock(BatchJobItemMapper.class);
        shadows = mock(ShadowService.class);
        commands = mock(CommandService.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        productService = mock(ProductService.class);
        packages = mock(OtaPackageService.class);
        service = new BatchJobService(jobs, items, mock(BatchTargetResolver.class), productService,
                mock(ProductMapper.class), mock(DeviceMapper.class), shadows, commands, mock(PresenceStore.class),
                packages, CONFIGURED_OTA, mock(TenantMapper.class), tx, JSON, Clock.fixed(NOW, ZoneOffset.UTC),
                BatchProperties.defaults());
    }

    /** 已配置下载地址的 OTA 配置。 */
    private static final OtaProperties CONFIGURED_OTA = new OtaProperties("http://localhost:8090",
            Duration.ofMinutes(2), Duration.ofSeconds(10), 500, Duration.ofDays(90),
            OtaProperties.DEFAULT_MAX_PACKAGE_BYTES, Duration.ofHours(24));

    @AfterEach
    void clear() {
        AuthorizationContext.clear();
    }

    private static CreateBatchJobRequest request(String name, String type, Integer rate, Integer deadlineHours) {
        return new CreateBatchJobRequest(name, type, "pk1", null, JSON.createObjectNode(), rate, null, null, null,
                deadlineHours);
    }

    @Test
    void validateAppliesDefaults() {
        BatchJobService.Params p = BatchJobService.validate(request("  限值 80  ", "SET_DESIRED", null, null));
        assertThat(p.name()).isEqualTo("限值 80");
        assertThat(p.type()).isEqualTo(BatchJobType.SET_DESIRED);
        assertThat(p.rate()).isEqualTo(10);
        assertThat(p.maxInFlight()).isEqualTo(100);
        assertThat(p.canarySize()).isZero();
        assertThat(p.failureThreshold()).isEqualTo(20);
        assertThat(p.deadlineHours()).isEqualTo(24);
    }

    @Test
    void validateRejectsBadFields() {
        String name64 = "批".repeat(64);
        assertThat(BatchJobService.validate(request(name64, "INVOKE_SERVICE", 100, 72)).name()).hasSize(64);
        for (CreateBatchJobRequest bad : List.of(request("批".repeat(65), "SET_DESIRED", null, null),
                request("  ", "SET_DESIRED", null, null), request("x", "REBOOT", null, null),
                request("x", null, null, null), request("x", "SET_DESIRED", 0, null),
                request("x", "SET_DESIRED", 101, null), request("x", "SET_DESIRED", null, 73),
                request("x", "SET_DESIRED", null, 0),
                new CreateBatchJobRequest("x", "SET_DESIRED", " ", null, JSON.createObjectNode(), null, null, null, null, null),
                new CreateBatchJobRequest("x", "SET_DESIRED", "pk1", null, null, null, null, null, null, null),
                new CreateBatchJobRequest("x", "SET_DESIRED", "pk1", null, JSON.createObjectNode(), null, 1001, null, null, null),
                new CreateBatchJobRequest("x", "SET_DESIRED", "pk1", null, JSON.createObjectNode(), null, null, -1, null, null),
                new CreateBatchJobRequest("x", "SET_DESIRED", "pk1", null, JSON.createObjectNode(), null, null, null, 101, null))) {
            assertThatThrownBy(() -> BatchJobService.validate(bad)).as(String.valueOf(bad))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
        assertThatThrownBy(() -> BatchJobService.validate(null)).isInstanceOf(ApiException.class);
    }

    @Test
    void previewTypeDefaultsToSetDesired() {
        BatchTargetResolver resolver = mock(BatchTargetResolver.class);
        ProductService productService = mock(ProductService.class);
        dev.conduit.server.product.Product product = new dev.conduit.server.product.Product();
        product.setId(5L);
        when(productService.require("pk1")).thenReturn(product);
        when(resolver.count(any(), any(), anyString())).thenReturn(0);
        BatchJobService svc = new BatchJobService(jobs, items, resolver, productService, mock(ProductMapper.class),
                mock(DeviceMapper.class), shadows, commands, mock(PresenceStore.class), mock(OtaPackageService.class),
                CONFIGURED_OTA, mock(TenantMapper.class), mock(TransactionTemplate.class), JSON,
                Clock.fixed(NOW, ZoneOffset.UTC), BatchProperties.defaults());

        svc.preview(new BatchJobDtos.PreviewRequest("pk1", null, null));
        verify(resolver).count(any(), any(), eq("device.command"));

        svc.preview(new BatchJobDtos.PreviewRequest("pk1", null, "ROTATE_SECRET"));
        verify(resolver).count(any(), any(), eq("device.secret.rotate"));
    }

    @Test
    void previewRejectsUnknownType() {
        assertThatThrownBy(() -> service.preview(new BatchJobDtos.PreviewRequest("pk1", null, "REBOOT")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void rotatePayloadMustBeEmpty() {
        assertThat(service.normalizePayload(BatchJobType.ROTATE_SECRET, "pk1", null)).isEqualTo(JSON.createObjectNode());
        assertThat(service.normalizePayload(BatchJobType.ROTATE_SECRET, "pk1", JSON.createObjectNode()))
                .isEqualTo(JSON.createObjectNode());
        assertThatThrownBy(() -> service.normalizePayload(BatchJobType.ROTATE_SECRET, "pk1",
                JSON.createObjectNode().put("x", 1)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.code()).isEqualTo("INVALID_PAYLOAD");
                });
        assertThatThrownBy(() -> service.normalizePayload(BatchJobType.ROTATE_SECRET, "pk1", JSON.createArrayNode()))
                .isInstanceOf(ApiException.class);
        // 创建请求的字段校验：ROTATE_SECRET 允许不带载荷
        assertThat(BatchJobService.validate(new CreateBatchJobRequest("x", "ROTATE_SECRET", "pk1", null, null, null,
                null, null, null, null)).type()).isEqualTo(BatchJobType.ROTATE_SECRET);
    }

    /** 产品 pk1（id 5）下有包 id 11（版本 1.2.0）。 */
    private void packageOfPk1() {
        dev.conduit.server.product.Product product = new dev.conduit.server.product.Product();
        product.setId(5L);
        product.setProductKey("pk1");
        when(productService.require("pk1")).thenReturn(product);
        OtaPackage pkg = new OtaPackage();
        pkg.setId(11L);
        pkg.setProductId(5L);
        pkg.setVersion("1.2.0");
        when(packages.findForProduct(anyLong(), anyLong())).thenReturn(java.util.Optional.empty());
        when(packages.findForProduct(5L, 11L)).thenReturn(java.util.Optional.of(pkg));
    }

    @Test
    void upgradePayloadRequiresPackageOfSameProduct() throws Exception {
        packageOfPk1();
        assertThat(service.normalizePayload(BatchJobType.UPGRADE_FIRMWARE, "pk1",
                JSON.readTree("{\"packageId\":11,\"timeoutMinutes\":30}")).toString())
                .isEqualTo("{\"packageId\":11,\"timeoutMinutes\":30}");
        // 包属于其他产品或不存在：400 PACKAGE_NOT_FOUND
        assertThatThrownBy(() -> service.normalizePayload(BatchJobType.UPGRADE_FIRMWARE, "pk1",
                JSON.readTree("{\"packageId\":12}")))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.code()).isEqualTo("PACKAGE_NOT_FOUND");
                });
        // 缺包 id、有效期越界：400
        for (String bad : List.of("{}", "{\"packageId\":11,\"timeoutMinutes\":4}",
                "{\"packageId\":11,\"timeoutMinutes\":1441}", "{\"packageId\":\"x\"}")) {
            assertThatThrownBy(() -> service.normalizePayload(BatchJobType.UPGRADE_FIRMWARE, "pk1", JSON.readTree(bad)))
                    .as(bad)
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
    }

    /** 未配置下载地址：批量升级的创建与预览都 503 OTA_NOT_CONFIGURED，不建任务、不圈选。 */
    @Test
    void upgradeRequiresDownloadUrlOnCreateAndPreview() {
        BatchTargetResolver resolver = mock(BatchTargetResolver.class);
        dev.conduit.server.product.Product product = new dev.conduit.server.product.Product();
        product.setId(5L);
        product.setProductKey("pk1");
        when(productService.require("pk1")).thenReturn(product);
        BatchJobService svc = new BatchJobService(jobs, items, resolver, productService, mock(ProductMapper.class),
                mock(DeviceMapper.class), shadows, commands, mock(PresenceStore.class), packages,
                OtaProperties.defaults(), mock(TenantMapper.class), mock(TransactionTemplate.class), JSON,
                Clock.fixed(NOW, ZoneOffset.UTC), BatchProperties.defaults());
        packageOfPk1();

        CreateBatchJobRequest create = new CreateBatchJobRequest("批量升级", "UPGRADE_FIRMWARE", "pk1", null,
                JSON.createObjectNode().put("packageId", 11), null, null, null, null, null);
        assertThatThrownBy(() -> svc.create(admin, create))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(e.code()).isEqualTo("OTA_NOT_CONFIGURED");
                });
        assertThatThrownBy(() -> svc.preview(new BatchJobDtos.PreviewRequest("pk1", null, "UPGRADE_FIRMWARE")))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(e.code()).isEqualTo("OTA_NOT_CONFIGURED");
                });
        verify(resolver, never()).count(any(), any(), anyString());
        verify(jobs, never()).insert(any(BatchJob.class));
        // 其他类型不受影响
        svc.preview(new BatchJobDtos.PreviewRequest("pk1", null, "SET_DESIRED"));
        verify(resolver).count(any(), any(), eq("device.command"));
    }

    @Test
    void upgradePayloadRejectsUnknownField() {
        packageOfPk1();
        assertThatThrownBy(() -> service.normalizePayload(BatchJobType.UPGRADE_FIRMWARE, "pk1",
                JSON.readTree("{\"packageId\":11,\"force\":true}")))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.code()).isEqualTo("UNKNOWN_FIELD");
                });
    }

    @Test
    void upgradeTimeoutDefaultsTo60() throws Exception {
        packageOfPk1();
        assertThat(service.normalizePayload(BatchJobType.UPGRADE_FIRMWARE, "pk1", JSON.readTree("{\"packageId\":11}"))
                .toString()).isEqualTo("{\"packageId\":11,\"timeoutMinutes\":60}");
    }

    @Test
    void everyTypeHasTargetPermission() {
        for (BatchJobType type : BatchJobType.values()) {
            assertThat(type.targetPermission()).as(type.name()).isNotBlank();
        }
        assertThat(BatchJobType.SET_DESIRED.targetPermission()).isEqualTo("device.command");
        assertThat(BatchJobType.INVOKE_SERVICE.targetPermission()).isEqualTo("device.command");
        assertThat(BatchJobType.ROTATE_SECRET.targetPermission()).isEqualTo("device.secret.rotate");
        assertThat(BatchJobType.UPGRADE_FIRMWARE.targetPermission()).isEqualTo("device.command");
        assertThat(BatchJobType.UPGRADE_FIRMWARE.needsOnlineCheck()).isTrue();
        assertThat(BatchJobType.SET_DESIRED.needsOnlineCheck()).isFalse();
        assertThat(BatchJobType.INVOKE_SERVICE.needsOnlineCheck()).isTrue();
        assertThat(BatchJobType.ROTATE_SECRET.needsOnlineCheck()).isTrue();
    }

    @Test
    void payloadErrorsBecome400KeepingOriginalCode() throws Exception {
        when(commands.validateParams(eq("pk1"), eq("nope"), any()))
                .thenThrow(ApiException.notFound("SERVICE_NOT_FOUND", "named", "nope"));
        assertThatThrownBy(() -> service.normalizePayload(BatchJobType.INVOKE_SERVICE, "pk1",
                JSON.readTree("{\"service\":\"nope\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.code()).isEqualTo("SERVICE_NOT_FOUND");
                });
        when(commands.validateParams(eq("pk1"), eq("setValve"), any())).thenThrow(ApiException.badRequestJoined("INVALID_PARAMS",
                        java.util.List.of(dev.conduit.server.web.LocalizedMessage.of("message.paramValue.required", "open"))));
        assertThatThrownBy(() -> service.normalizePayload(BatchJobType.INVOKE_SERVICE, "pk1",
                JSON.readTree("{\"service\":\"setValve\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("INVALID_PAYLOAD"));
    }

    @Test
    void desiredPayloadIsNormalizedAndClearsRejected() throws Exception {
        Map<String, com.fasterxml.jackson.databind.JsonNode> ok = new LinkedHashMap<>();
        ok.put("powerLimit", JSON.readTree("80"));
        when(shadows.validateDesired(eq("pk1"), any())).thenReturn(ok);
        assertThat(service.normalizePayload(BatchJobType.SET_DESIRED, "pk1",
                JSON.readTree("{\"desired\":{\"powerLimit\":80}}")).toString())
                .isEqualTo("{\"desired\":{\"powerLimit\":80}}");

        Map<String, com.fasterxml.jackson.databind.JsonNode> clear = new LinkedHashMap<>();
        clear.put("powerLimit", null);
        when(shadows.validateDesired(eq("pk2"), any())).thenReturn(clear);
        assertThatThrownBy(() -> service.normalizePayload(BatchJobType.SET_DESIRED, "pk2",
                JSON.readTree("{\"desired\":{\"powerLimit\":null}}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("INVALID_PAYLOAD"));
    }

    private static AuthorizedScope.Grant grant(String role, String scope, Long project, Long site) {
        return new AuthorizedScope.Grant(role, scope, project, site, PermissionCatalog.ROLES.get(role).permissions());
    }

    @Test
    void scopeRules() {
        var projectAdmin = new AuthorizedScope(1L, List.of(grant("PROJECT_ADMIN", "PROJECT", 10L, null)), true);
        // 全租户任务须租户级持有
        assertThat(BatchAccess.allows(projectAdmin, BatchAccess.READ, null, null)).isFalse();
        // 本项目及其站点上的任务
        assertThat(BatchAccess.allows(projectAdmin, BatchAccess.MANAGE, 10L, null)).isTrue();
        assertThat(BatchAccess.allows(projectAdmin, BatchAccess.MANAGE, 10L, 101L)).isTrue();
        assertThat(BatchAccess.allows(projectAdmin, BatchAccess.READ, 11L, null)).isFalse();

        var siteViewer = new AuthorizedScope(1L, List.of(grant("VIEWER", "SITE", 10L, 101L)), true);
        assertThat(BatchAccess.allows(siteViewer, BatchAccess.READ, 10L, 101L)).isTrue();
        // 站点级绑定看不到整个项目范围的任务
        assertThat(BatchAccess.allows(siteViewer, BatchAccess.READ, 10L, null)).isFalse();
        assertThat(BatchAccess.allows(siteViewer, BatchAccess.MANAGE, 10L, 101L)).isFalse();

        var operator = new AuthorizedScope(1L, List.of(grant("OPERATOR", "PROJECT", 10L, null)), true);
        assertThat(BatchAccess.allows(operator, BatchAccess.READ, 10L, null)).isTrue();
        assertThat(BatchAccess.allows(operator, BatchAccess.MANAGE, 10L, null)).isFalse();

        var readOnlyAdmin = new AuthorizedScope(1L, List.of(grant("TENANT_ADMIN", "TENANT", null, null)), false);
        assertThat(BatchAccess.allows(readOnlyAdmin, BatchAccess.READ, null, null)).isTrue();
        assertThat(BatchAccess.allows(readOnlyAdmin, BatchAccess.MANAGE, null, null)).isFalse();

        // shadow 模式不按范围判断
        assertThat(BatchAccess.allows((AuthorizedScope) null, BatchAccess.MANAGE, null, null)).isTrue();
        assertThat(BatchAccess.grants(siteViewer, BatchAccess.READ))
                .isEqualTo(new BatchAccess.Grants(Set.of(), Set.of(101L)));
    }

    @Test
    void withPermissionSwapsAndRestoresContext() {
        var scope = new AuthorizedScope(1L, List.of(grant("TENANT_ADMIN", "TENANT", null, null)), true);
        AuthorizationContext.set(scope, BatchAccess.MANAGE);
        String inside = BatchAccess.withPermission("device.command", () -> AuthorizationContext.current().permission());
        assertThat(inside).isEqualTo("device.command");
        assertThat(AuthorizationContext.current().permission()).isEqualTo(BatchAccess.MANAGE);
        AuthorizationContext.clear();
        assertThat(BatchAccess.withPermission("device.command", AuthorizationContext::current)).isNull();
    }

    private static Asset asset(long id, Long parent) {
        Asset a = new Asset();
        a.setId(id);
        a.setParentId(parent);
        return a;
    }

    @Test
    void assetSubtreeIncludesAllDescendantsOnly() {
        List<Asset> site = List.of(asset(1, null), asset(2, 1L), asset(3, 2L), asset(4, 3L), asset(5, null),
                asset(6, 5L));
        assertThat(BatchTargetResolver.subtree(2, site)).containsExactlyInAnyOrder(2L, 3L, 4L);
        assertThat(BatchTargetResolver.subtree(6, site)).containsExactly(6L);
        // 有环的数据也会终止
        assertThat(BatchTargetResolver.subtree(7, List.of(asset(7, 8L), asset(8, 7L)))).containsExactlyInAnyOrder(7L, 8L);
    }

    @Test
    void retryStatesOnlyFailedAndUnknown() {
        assertThat(BatchTargetResolver.retryStates(null)).containsExactlyInAnyOrder(BatchItemState.FAILED,
                BatchItemState.UNKNOWN);
        assertThat(BatchTargetResolver.retryStates(List.of("FAILED"))).containsExactly(BatchItemState.FAILED);
        assertThatThrownBy(() -> BatchTargetResolver.retryStates(List.of("SUCCEEDED"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> BatchTargetResolver.retryStates(List.of("bogus"))).isInstanceOf(ApiException.class);
    }

    private BatchJob job(BatchJobState state) {
        BatchJob j = new BatchJob();
        j.setId(5L);
        j.setTenantId(1L);
        j.setState(state);
        j.setTotal(3);
        j.setPendingCount(3);
        j.setRunningCount(0);
        j.setSucceededCount(0);
        j.setFailedCount(0);
        j.setSkippedCount(0);
        j.setUnknownCount(0);
        j.setRate(10);
        j.setMaxInFlight(100);
        j.setCanarySize(0);
        j.setFailureThreshold(20);
        j.setMinSamplesForThreshold(10);
        return j;
    }

    @Test
    void cancelWithoutLiveLeaseFinalizesPendingItems() {
        when(jobs.selectById(5L)).thenReturn(job(BatchJobState.RUNNING));
        when(jobs.cancelUnleased(eq(5L), any())).thenReturn(1);
        when(items.skipPending(eq(5L), eq("CANCELLED"), any())).thenReturn(3);
        service.cancel(admin, 5L);
        verify(jobs).movePendingToSkipped(eq(5L), eq(3), any(OffsetDateTime.class));
        verify(jobs, never()).cancel(anyLong(), any());
    }

    @Test
    void cancelWithLiveLeaseOnlyChangesState() {
        when(jobs.selectById(5L)).thenReturn(job(BatchJobState.RUNNING));
        when(jobs.cancelUnleased(eq(5L), any())).thenReturn(0);
        when(jobs.cancel(eq(5L), any())).thenReturn(1);
        service.cancel(admin, 5L);
        verify(items, never()).skipPending(anyLong(), any(), any());
        verify(jobs, never()).movePendingToSkipped(anyLong(), org.mockito.ArgumentMatchers.anyInt(), any());
    }

    @Test
    void controlOnWrongStateIsConflictAndMissingJobIs404() {
        when(jobs.selectById(5L)).thenReturn(job(BatchJobState.COMPLETED));
        assertThatThrownBy(() -> service.cancel(admin, 5L))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("JOB_STATE_CONFLICT"));
        assertThatThrownBy(() -> service.pause(admin, 5L))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("JOB_STATE_CONFLICT"));
        assertThatThrownBy(() -> service.resume(admin, 5L))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("JOB_STATE_CONFLICT"));
        assertThatThrownBy(() -> service.get(6L))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    /** 因固件包删除而暂停的任务不能继续：409 PACKAGE_DELETED（其他原因的暂停照常继续）。 */
    @Test
    void resumePackageDeletedIsConflictWithOwnCode() {
        BatchJob paused = job(BatchJobState.PAUSED);
        paused.setPauseReason(PauseReason.PACKAGE_DELETED);
        when(jobs.selectById(5L)).thenReturn(paused);
        when(jobs.resume(eq(5L), anyLong(), anyString(), org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.resume(admin, 5L))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.code()).isEqualTo("PACKAGE_DELETED");
                    assertThat(dev.conduit.server.web.TestErrorMessages.zh(e)).contains("取消后用新包重建");
                });
    }

    @Test
    void jobOutsideEnforcedScopeIs404() {
        BatchJob tenantWide = job(BatchJobState.RUNNING);
        when(jobs.selectById(5L)).thenReturn(tenantWide);
        AuthorizationContext.set(new AuthorizedScope(1L, List.of(grant("PROJECT_ADMIN", "PROJECT", 10L, null)), true),
                BatchAccess.MANAGE);
        assertThatThrownBy(() -> service.pause(admin, 5L))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        verify(jobs, never()).pause(anyLong(), any());
    }
}
