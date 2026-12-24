package dev.conduit.server.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchContext;
import dev.conduit.server.batch.BatchLeaseFence;
import dev.conduit.server.batch.BatchLeaseLostException;
import dev.conduit.server.command.CommandDtos.CommandView;
import dev.conduit.server.command.CommandDtos.IssueCommandRequest;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.device.gateway.DownlinkRouter;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.ServiceDefinition;
import dev.conduit.server.thingmodel.ServiceDefinitionMapper;
import dev.conduit.server.thingmodel.ServiceDefinitionService;
import dev.conduit.server.thingmodel.ServiceParam;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@link CommandService} 的单元测试（依赖全部替身）：下发前置检查顺序、事务提交后才写下行流、写流失败 503。 */
class CommandServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-25T08:00:00.123456Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    private DeviceService deviceService;
    private DeviceMapper deviceMapper;
    private ProductMapper productMapper;
    private ServiceDefinitionService serviceDefinitions;
    private ServiceDefinitionMapper serviceMapper;
    private PresenceStore presence;
    private final DeviceIdentityLookup identities = mock(DeviceIdentityLookup.class);
    private DeviceCommandMapper commands;
    private DownlinkBus downlink;
    private TransactionTemplate tx;
    private BatchLeaseFence fence;
    private CommandService service;
    private Device device;
    private final AuthPrincipal admin = new AuthPrincipal(7L, 1L, "ops-admin", "TENANT_ADMIN");

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        deviceService = mock(DeviceService.class);
        deviceMapper = mock(DeviceMapper.class);
        productMapper = mock(ProductMapper.class);
        serviceDefinitions = mock(ServiceDefinitionService.class);
        serviceMapper = mock(ServiceDefinitionMapper.class);
        presence = mock(PresenceStore.class);
        commands = mock(DeviceCommandMapper.class);
        downlink = mock(DownlinkBus.class);
        tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
        fence = mock(BatchLeaseFence.class);
        service = new CommandService(deviceService, deviceMapper, productMapper, serviceDefinitions, serviceMapper,
                presence, commands, downlink, tx, JSON, Clock.fixed(NOW, ZoneOffset.UTC),
                new CommandProperties(5, Duration.ofSeconds(30), Duration.ofDays(90), Duration.ofSeconds(2)), fence,
                new DownlinkRouter(presence, identities));

        device = new Device();
        device.setId(11L);
        device.setTenantId(1L);
        device.setProductId(21L);
        device.setDeviceKey("dk1");
        device.setStatus(Device.ENABLED);
        when(deviceService.require("dk1")).thenReturn(device);
        Product product = new Product();
        product.setId(21L);
        product.setProductKey("pk1");
        when(productMapper.selectById(21L)).thenReturn(product);
        ServiceDefinition def = new ServiceDefinition();
        def.setIdentifier("setValve");
        def.setName("设置阀门");
        def.setTimeoutSeconds(10);
        def.setInputParams(List.of(new ServiceParam("open", "开关", DataType.BOOL, true, null, null, null, null, null)));
        when(serviceDefinitions.find("pk1", "setValve")).thenReturn(Optional.of(def));
        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(true, 1L, "")));
        when(deviceMapper.lockById(11L)).thenReturn(11L);
        when(commands.selectCount(any())).thenReturn(0L);
        when(downlink.publish(any())).thenReturn("1-0");
    }

    private IssueCommandRequest request(String service, String params) throws Exception {
        return new IssueCommandRequest(service, params == null ? null : JSON.readTree(params));
    }

    private static void assertCode(ApiException e, HttpStatus status, String code) {
        assertThat(e.status()).isEqualTo(status);
        assertThat(e.code()).isEqualTo(code);
    }

    @Test
    void commandToGatewayChildUsesGatewayTopic() throws Exception {
        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(true, 1L, "", PresenceStore.viaGateway("gw-1"))));
        when(identities.findForDownlink("gw-1")).thenReturn(Optional.of(new DeviceIdentity(99L, "gw-1", 1L,
                Device.ENABLED, "v", "s", "gw-pk", "ACTIVE", null, null, null, null)));
        device.setGatewayDeviceId(99L);

        service.issue(admin, "dk1", request("setValve", "{\"open\":true}"));

        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(sent.capture());
        DownlinkCommand d = sent.getValue();
        // 条目仍属于子设备（发送报告按子设备回写），完整 topic 指向网关的 down/sub/service
        assertThat(d.productKey()).isEqualTo("pk1");
        assertThat(d.deviceKey()).isEqualTo("dk1");
        assertThat(d.topic()).isEqualTo("down/service");
        assertThat(d.fullTopic()).isEqualTo("conduit/gw-pk/gw-1/down/sub/service");
        JsonNode payload = JSON.readTree(d.payload());
        assertThat(payload.fieldNames()).toIterable()
                .containsExactly("id", "service", "params", "ts", "expiresAt", "deviceKey");
        assertThat(payload.get("deviceKey").asText()).isEqualTo("dk1");
        assertThat(payload.get("params").toString()).isEqualTo("{\"open\":true}");
    }

    @Test
    void unboundChildStillOnlineViaOldGatewayIsSentDirect() throws Exception {
        // 解绑写出的下线失败：在线状态仍是「经 gw-1」，设备行已没有网关
        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(true, 1L, "", PresenceStore.viaGateway("gw-1"))));
        when(identities.findForDownlink("gw-1")).thenReturn(Optional.of(new DeviceIdentity(99L, "gw-1", 1L,
                Device.ENABLED, "v", "s", "gw-pk", "ACTIVE", null, null, null, null)));

        service.issue(admin, "dk1", request("setValve", "{\"open\":true}"));

        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(sent.capture());
        assertThat(sent.getValue().fullTopic()).isNull();
        assertThat(JSON.readTree(sent.getValue().payload()).has("deviceKey")).isFalse();
    }

    @Test
    void validationErrorsDoNotResolveGatewayRoute() {
        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(true, 1L, "", PresenceStore.viaGateway("gw-1"))));

        assertThrows(ApiException.class, () -> service.issue(admin, "dk1", request("nope", "{}")));
        assertThrows(ApiException.class, () -> service.issue(admin, "dk1", request("setValve", "{\"open\":5}")));

        verify(identities, never()).findForDownlink(anyString());
    }

    @Test
    void commandToDirectChildUnchanged() throws Exception {
        service.issue(admin, "dk1", request("setValve", "{\"open\":true}"));

        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(sent.capture());
        assertThat(sent.getValue().fullTopic()).isNull();
        assertThat(JSON.readTree(sent.getValue().payload()).has("deviceKey")).isFalse();
        verify(identities, never()).findForDownlink(anyString());
    }

    @Test
    void issuesInsideTransactionThenPublishesPayload() throws Exception {
        CommandView view = service.issue(admin, "dk1", request("setValve", "{\"open\":false}"));

        InOrder order = inOrder(deviceMapper, commands, downlink);
        order.verify(deviceMapper).lockById(11L);
        order.verify(commands).selectCount(any());
        ArgumentCaptor<DeviceCommand> row = ArgumentCaptor.forClass(DeviceCommand.class);
        order.verify(commands).insert(row.capture());
        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        order.verify(downlink).publish(sent.capture());

        DeviceCommand r = row.getValue();
        assertThat(r.getId()).matches("^c-[0-9A-HJKMNP-TV-Z]{26}$");
        assertThat(r.getStatus()).isEqualTo(DeviceCommand.PENDING);
        assertThat(r.getTenantId()).isEqualTo(1L);
        assertThat(r.getDeviceId()).isEqualTo(11L);
        assertThat(r.getProductKey()).isEqualTo("pk1");
        assertThat(r.getCreatedBy()).isEqualTo(7L);
        assertThat(r.getCreatedByName()).isEqualTo("ops-admin");
        assertThat(r.getImpersonated()).isFalse();
        long created = r.getCreatedAt().toInstant().toEpochMilli();
        assertThat(created).isEqualTo(NOW.toEpochMilli());
        assertThat(r.getExpiresAt().toInstant().toEpochMilli()).isEqualTo(created + 10_000);
        assertThat(r.getParams().toString()).isEqualTo("{\"open\":false}");

        DownlinkCommand d = sent.getValue();
        assertThat(d.commandId()).isEqualTo(r.getId());
        assertThat(d.productKey()).isEqualTo("pk1");
        assertThat(d.deviceKey()).isEqualTo("dk1");
        assertThat(d.topic()).isEqualTo("down/service");
        assertThat(d.expiresAt()).isEqualTo(created + 10_000);
        JsonNode payload = JSON.readTree(d.payload());
        assertThat(payload.fieldNames()).toIterable().containsExactly("id", "service", "params", "ts", "expiresAt");
        assertThat(payload.get("id").asText()).isEqualTo(r.getId());
        assertThat(payload.get("service").asText()).isEqualTo("setValve");
        assertThat(payload.get("params").toString()).isEqualTo("{\"open\":false}");
        assertThat(payload.get("ts").asLong()).isEqualTo(created);
        assertThat(payload.get("expiresAt").asLong()).isEqualTo(created + 10_000);

        assertThat(view.id()).isEqualTo(r.getId());
        assertThat(view.status()).isEqualTo("PENDING");
        assertThat(view.serviceName()).isEqualTo("设置阀门");
        assertThat(view.params()).containsEntry("open", false);
        assertThat(view.expiresAt()).isEqualTo(Instant.ofEpochMilli(created + 10_000));
    }

    @Test
    void impersonatedIssueRecordsPlatformAdmin() throws Exception {
        AuthPrincipal impersonator = new AuthPrincipal(3L, 1L, "sysadmin", "TENANT_ADMIN", 3L, false);
        CommandView view = service.issue(impersonator, "dk1", request("setValve", "{\"open\":true}"));
        assertThat(view.impersonated()).isTrue();
        assertThat(view.createdByName()).isEqualTo("sysadmin");
    }

    @Test
    void disabledDeviceIsRejectedBeforeOfflineCheck() {
        device.setStatus(Device.DISABLED);
        when(presence.get("dk1")).thenReturn(Optional.empty());
        ApiException e = assertThrows(ApiException.class,
                () -> service.issue(admin, "dk1", request("setValve", "{\"open\":true}")));
        assertCode(e, HttpStatus.CONFLICT, "DEVICE_DISABLED");
        verify(commands, never()).insert(any(DeviceCommand.class));
        verify(downlink, never()).publish(any());
    }

    @Test
    void offlineOrUnknownPresenceIsRejected() {
        when(presence.get("dk1")).thenReturn(Optional.empty());
        ApiException e = assertThrows(ApiException.class,
                () -> service.issue(admin, "dk1", request("setValve", "{\"open\":true}")));
        assertCode(e, HttpStatus.CONFLICT, "DEVICE_OFFLINE");

        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(false, 1L, "")));
        e = assertThrows(ApiException.class,
                () -> service.issue(admin, "dk1", request("setValve", "{\"open\":true}")));
        assertCode(e, HttpStatus.CONFLICT, "DEVICE_OFFLINE");
        verify(commands, never()).insert(any(DeviceCommand.class));
    }

    @Test
    void unknownServiceIs404() {
        when(serviceDefinitions.find("pk1", "nope")).thenReturn(Optional.empty());
        ApiException e = assertThrows(ApiException.class, () -> service.issue(admin, "dk1", request("nope", "{}")));
        assertCode(e, HttpStatus.NOT_FOUND, "SERVICE_NOT_FOUND");
    }

    @Test
    void blankServiceIs400() {
        ApiException e = assertThrows(ApiException.class, () -> service.issue(admin, "dk1", request(" ", "{}")));
        assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void invalidParamsAre400WithoutRecord() {
        ApiException e = assertThrows(ApiException.class,
                () -> service.issue(admin, "dk1", request("setValve", "{\"open\":1}")));
        assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(commands, never()).insert(any(DeviceCommand.class));
    }

    @Test
    void sixthUnfinishedCommandIsRejectedInsideLock() {
        when(commands.selectCount(any())).thenReturn(5L);
        ApiException e = assertThrows(ApiException.class,
                () -> service.issue(admin, "dk1", request("setValve", "{\"open\":true}")));
        assertCode(e, HttpStatus.CONFLICT, "TOO_MANY_PENDING");
        verify(deviceMapper).lockById(11L);
        verify(commands, never()).insert(any(DeviceCommand.class));
        verify(downlink, never()).publish(any());
    }

    @Test
    void deviceGoneBeforeLockIs404WithoutRecord() {
        when(deviceMapper.lockById(11L)).thenReturn(null);
        ApiException e = assertThrows(ApiException.class,
                () -> service.issue(admin, "dk1", request("setValve", "{\"open\":true}")));
        assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(dev.conduit.server.web.TestErrorMessages.zh(e)).isEqualTo("设备不存在: dk1");
        verify(commands, never()).insert(any(DeviceCommand.class));
        verify(downlink, never()).publish(any());
    }

    @Test
    void publishFailureIs503AndRecordStays() {
        when(downlink.publish(any())).thenThrow(new IllegalStateException("redis timeout"));
        ApiException e = assertThrows(ApiException.class,
                () -> service.issue(admin, "dk1", request("setValve", "{\"open\":true}")));
        assertCode(e, HttpStatus.SERVICE_UNAVAILABLE, "COMMAND_DISPATCH_UNCERTAIN");
        verify(commands).insert(any(DeviceCommand.class));
    }

    @Test
    void failedCommitNeverPublishes() {
        doThrow(new TransactionSystemException("commit failed")).when(tx).execute(any());
        assertThrows(TransactionSystemException.class,
                () -> service.issue(admin, "dk1", request("setValve", "{\"open\":true}")));
        verify(downlink, never()).publish(any());
    }

    @Test
    void listRejectsUnknownStatus() {
        ApiException e = assertThrows(ApiException.class, () -> service.list("dk1", "DONE", 1, 10));
        assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void getOfAnotherDevicesCommandIs404() {
        when(commands.selectOne(any())).thenReturn(null);
        ApiException e = assertThrows(ApiException.class, () -> service.get("dk1", "c-01JD3K0000000000000000000A"));
        assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND);
        verify(deviceService).require("dk1");
        verify(deviceMapper, never()).lockById(anyLong());
    }
    // ---- 批量入口（V0.4-A3 spec 7）----

    private BatchContext batch() {
        return new BatchContext(42L, admin);
    }

    @Test
    void issueForBatchChecksLeaseBeforeLockingDevice() throws Exception {
        BatchContext ctx = new BatchContext(42L, admin, "runner-a");
        service.issueForBatch(ctx, "dk1", request("setValve", "{\"open\":true}"));
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(fence, deviceMapper, commands);
        order.verify(fence).hold(ctx);
        order.verify(deviceMapper).lockById(11L);
        order.verify(commands).insert(any(DeviceCommand.class));
    }

    @Test
    void issueForBatchWithLostLeaseCreatesNothing() throws Exception {
        BatchContext ctx = new BatchContext(42L, admin, "runner-a");
        org.mockito.Mockito.doThrow(new BatchLeaseLostException(42L)).when(fence).hold(ctx);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.issueForBatch(ctx, "dk1", request("setValve", "{\"open\":true}")))
                .isInstanceOf(BatchLeaseLostException.class);
        verify(deviceMapper, never()).lockById(anyLong());
        verify(commands, never()).insert(any(DeviceCommand.class));
        verify(downlink, never()).publish(any());
    }

    @Test
    void issueForBatchReturnsOfflineInsteadOfThrowing() throws Exception {
        when(presence.get("dk1")).thenReturn(Optional.empty());
        IssueOutcome out = service.issueForBatch(batch(), "dk1", request("setValve", "{\"open\":true}"));
        assertThat(out.kind()).isEqualTo(IssueOutcome.Kind.OFFLINE);
        assertThat(out.commandId()).isNull();
        verify(commands, never()).insert(any(DeviceCommand.class));
        verify(downlink, never()).publish(any());
    }

    @Test
    void issueForBatchReturnsTooManyPending() throws Exception {
        when(commands.selectCount(any())).thenReturn(5L);
        IssueOutcome out = service.issueForBatch(batch(), "dk1", request("setValve", "{\"open\":true}"));
        assertThat(out.kind()).isEqualTo(IssueOutcome.Kind.TOO_MANY_PENDING);
        assertThat(out.commandId()).isNull();
        verify(commands, never()).insert(any(DeviceCommand.class));
        verify(downlink, never()).publish(any());
    }

    @Test
    void issueForBatchUncertainCarriesCommandId() throws Exception {
        when(downlink.publish(any())).thenThrow(new IllegalStateException("redis timeout"));
        IssueOutcome out = service.issueForBatch(batch(), "dk1", request("setValve", "{\"open\":true}"));
        assertThat(out.kind()).isEqualTo(IssueOutcome.Kind.DISPATCH_UNCERTAIN);
        ArgumentCaptor<DeviceCommand> row = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(commands).insert(row.capture());
        assertThat(out.commandId()).isEqualTo(row.getValue().getId());
    }

    @Test
    void issueForBatchWritesBatchJobIdAndLabel() throws Exception {
        IssueOutcome out = service.issueForBatch(batch(), "dk1", request("setValve", "{\"open\":true}"));
        assertThat(out.kind()).isEqualTo(IssueOutcome.Kind.ISSUED);
        ArgumentCaptor<DeviceCommand> row = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(commands).insert(row.capture());
        DeviceCommand r = row.getValue();
        assertThat(out.commandId()).isEqualTo(r.getId());
        assertThat(r.getBatchJobId()).isEqualTo(42L);
        assertThat(r.getCreatedBy()).isEqualTo(7L);
        assertThat(r.getCreatedByName()).isEqualTo("ops-admin（批量 #42）");
        verify(downlink).publish(any());
    }

    @Test
    void issueForBatchStillThrowsValidationErrors() throws Exception {
        when(serviceDefinitions.find("pk1", "nope")).thenReturn(Optional.empty());
        ApiException e = assertThrows(ApiException.class,
                () -> service.issueForBatch(batch(), "dk1", request("nope", "{}")));
        assertCode(e, HttpStatus.NOT_FOUND, "SERVICE_NOT_FOUND");
        e = assertThrows(ApiException.class,
                () -> service.issueForBatch(batch(), "dk1", request("setValve", "{\"open\":1}")));
        assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        device.setStatus(Device.DISABLED);
        e = assertThrows(ApiException.class,
                () -> service.issueForBatch(batch(), "dk1", request("setValve", "{\"open\":true}")));
        assertCode(e, HttpStatus.CONFLICT, "DEVICE_DISABLED");
        verify(commands, never()).insert(any(DeviceCommand.class));
    }

    @Test
    void singleIssueKeepsBatchJobIdNull() throws Exception {
        service.issue(admin, "dk1", request("setValve", "{\"open\":true}"));
        ArgumentCaptor<DeviceCommand> row = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(commands).insert(row.capture());
        assertThat(row.getValue().getBatchJobId()).isNull();
    }

    /** 批量任务创建时的预校验：服务与参数按同一规则规范化，不触碰设备、在线状态与记录。 */
    @Test
    void validateParamsNormalizesWithoutTouchingDevices() throws Exception {
        assertThat(service.validateParams("pk1", "setValve", JSON.readTree("{\"open\":true}")))
                .containsEntry("open", true);
        assertThatThrownBy(() -> service.validateParams("pk1", "nope", null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("SERVICE_NOT_FOUND"));
        assertThatThrownBy(() -> service.validateParams("pk1", "setValve", JSON.readTree("{\"open\":1}")))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.validateParams("pk1", " ", null)).isInstanceOf(ApiException.class);
        verifyNoInteractions(deviceService, commands, downlink);
    }
}
