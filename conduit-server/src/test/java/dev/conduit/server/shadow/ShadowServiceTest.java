package dev.conduit.server.shadow;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchContext;
import dev.conduit.server.batch.BatchLeaseFence;
import dev.conduit.server.batch.BatchLeaseLostException;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.device.gateway.DownlinkRouter;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.shadow.ShadowDtos.PatchDesiredRequest;
import dev.conduit.server.shadow.ShadowDtos.ShadowBatchOutcome;
import dev.conduit.server.shadow.ShadowDtos.ShadowDispatch;
import dev.conduit.server.shadow.ShadowDtos.ShadowView;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ShadowService} 单元测试（存储以内存替身模拟，{@link ShadowPublisher} 用真实实现）：
 * 不变不加版本、清除、只读属性可清除、数量与大小上限、离线只保存、提交后下发、下发去掉不可写属性、resync 空 409、日志不含值。
 */
class ShadowServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-03T08:00:00.123456Z");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final com.fasterxml.jackson.databind.node.JsonNodeFactory F =
            com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
    private static final String SECRET_VALUE = "very-secret-mode-value";

    private DeviceService deviceService;
    private ShadowStore store;
    private DownlinkBus downlink;
    private PresenceStore presence;
    private LatestValueStore latest;
    private TransactionTemplate tx;
    private final BatchLeaseFence fence = mock(BatchLeaseFence.class);
    private ShadowService service;
    private Device device;
    private Map<String, PropertySpec> model;
    private DeviceShadow row;
    private final AtomicBoolean inTx = new AtomicBoolean();
    private final AtomicBoolean committed = new AtomicBoolean();
    private final List<ListAppender<ILoggingEvent>> appenders = new ArrayList<>();
    private final AuthPrincipal admin = new AuthPrincipal(7L, 1L, "ops-admin", "TENANT_ADMIN");

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        deviceService = mock(DeviceService.class);
        ProductMapper products = mock(ProductMapper.class);
        ThingModelCache thingModels = mock(ThingModelCache.class);
        store = mock(ShadowStore.class);
        downlink = mock(DownlinkBus.class);
        presence = mock(PresenceStore.class);
        latest = mock(LatestValueStore.class);
        tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            inTx.set(true);
            try {
                Object r = ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null);
                committed.set(true);
                return r;
            } finally {
                inTx.set(false);
            }
        });
        service = new ShadowService(deviceService, products, mock(SiteMapper.class), thingModels, store,
                new ShadowPublisher(store, downlink, JSON, ShadowProperties.defaults(),
                        new DownlinkRouter(presence, mock(DeviceIdentityLookup.class))), presence, latest, tx, JSON,
                Clock.fixed(NOW, ZoneOffset.UTC), fence);

        device = new Device();
        device.setId(11L);
        device.setTenantId(1L);
        device.setProductId(21L);
        device.setSiteId(31L);
        device.setDeviceKey("dk1");
        device.setStatus(Device.ENABLED);
        when(deviceService.require("dk1")).thenReturn(device);
        Product product = new Product();
        product.setId(21L);
        product.setProductKey("pk1");
        when(products.selectById(21L)).thenReturn(product);

        model = new LinkedHashMap<>();
        model.put("valve", new PropertySpec("valve", "阀门", DataType.ENUM, null, null, null, null,
                Map.of(0L, "关闭", 1L, "开启"), true));
        model.put("powerLimit", new PropertySpec("powerLimit", "有功限值", DataType.INT, "%", 0.0, 100.0, null,
                Map.of(), true));
        model.put("mode", new PropertySpec("mode", "模式", DataType.TEXT, null, null, null, null, Map.of(), true));
        model.put("temp", new PropertySpec("temp", "温度", DataType.DOUBLE, "℃", null, null, 1, Map.of(), false));
        when(thingModels.find("pk1")).thenAnswer(inv -> Optional.of(new ProductProfile("standard-json", model)));
        online(true);
        when(latest.get("dk1")).thenReturn(Map.of());

        // 内存中的影子行
        when(store.find(11L)).thenAnswer(inv -> Optional.ofNullable(row));
        when(store.lockOrCreate(1L, 11L)).thenAnswer(inv -> {
            assertThat(inTx).as("lockOrCreate must run inside the transaction").isTrue();
            if (row == null) {
                row = newRow(0, Map.of());
            }
            return row;
        });
        doAnswer(inv -> {
            Map<String, DesiredEntry> d = inv.getArgument(1);
            row.setDesired(new LinkedHashMap<>(d));
            row.setVersion(inv.getArgument(2));
            return null;
        }).when(store).saveDesired(anyLong(), any(), anyLong());
        when(store.markSent(anyLong(), anyLong(), any(), any())).thenAnswer(inv -> {
            assertThat(inTx).as("markSent must not run inside the transaction").isFalse();
            row.setLastSentVersion(inv.getArgument(1));
            row.setSendAttempts(1);
            return true;
        });
        when(downlink.publish(any())).thenAnswer(inv -> {
            assertThat(committed).as("downlink must be written after commit").isTrue();
            assertThat(inTx).isFalse();
            return "1-0";
        });
    }

    @AfterEach
    void detach() {
        appenders.forEach(a -> ((Logger) LoggerFactory.getLogger(ShadowService.class)).detachAppender(a));
    }

    private void online(boolean value) {
        when(presence.get("dk1")).thenReturn(Optional.of(new Presence(value, 1L, "")));
    }

    private static DeviceShadow newRow(long version, Map<String, DesiredEntry> desired) {
        DeviceShadow s = new DeviceShadow();
        s.setDeviceId(11L);
        s.setTenantId(1L);
        s.setVersion(version);
        s.setAckedVersion(0L);
        s.setSendAttempts(0);
        s.setDesired(new LinkedHashMap<>(desired));
        return s;
    }

    private static DesiredEntry entry(JsonNode v, long version) {
        return new DesiredEntry(v, 1L, "someone", version);
    }

    private static PatchDesiredRequest req(String desired, Long expected) throws Exception {
        return new PatchDesiredRequest(JSON.readTree(desired), expected);
    }

    private static void assertCode(ApiException e, HttpStatus status, String code) {
        assertThat(e.status()).isEqualTo(status);
        assertThat(e.code()).isEqualTo(code);
    }

    @Test
    void onlineDevicePublishesAfterCommit() throws Exception {
        ShadowView v = service.patchDesired(admin, "dk1", req("{\"valve\":0,\"powerLimit\":60}", 0L));

        assertThat(v.version()).isEqualTo(1);
        assertThat(v.dispatch()).isEqualTo(ShadowDispatch.SENT);
        assertThat(row.getDesired()).containsKeys("valve", "powerLimit");
        assertThat(row.getDesired().get("valve").updatedBy()).isEqualTo("ops-admin");
        assertThat(row.getDesired().get("valve").updatedAt()).isEqualTo(NOW.toEpochMilli());
        assertThat(row.getDesired().get("valve").version()).isEqualTo(1);
        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(sent.capture());
        DownlinkCommand c = sent.getValue();
        assertThat(c.kind()).isEqualTo(DownlinkCommand.Kind.SHADOW);
        assertThat(c.topic()).isEqualTo("down/shadow");
        assertThat(c.commandId()).matches("^s-[0-9A-HJKMNP-TV-Z]{26}$");
        assertThat(c.productKey()).isEqualTo("pk1");
        assertThat(c.deviceKey()).isEqualTo("dk1");
        long ts = NOW.toEpochMilli();
        assertThat(c.expiresAt()).isEqualTo(ts + 60_000);
        JsonNode payload = JSON.readTree(c.payload());
        assertThat(payload.fieldNames()).toIterable().containsExactly("version", "desired", "ts");
        assertThat(payload.get("version").asLong()).isEqualTo(1);
        assertThat(payload.get("desired")).isEqualTo(JSON.readTree("{\"valve\":0,\"powerLimit\":60}"));
        assertThat(payload.get("ts").asLong()).isEqualTo(ts);
        // 新版本、从未下发：阈值取纪元（读行之后若别的实例已下发了这一版本，认领失败、不重复下发）
        verify(store).markSent(11L, 1L, NOW.truncatedTo(java.time.temporal.ChronoUnit.MILLIS), Instant.EPOCH);
    }

    @Test
    void offlineDeviceSavesWithoutPublish() throws Exception {
        online(false);
        ShadowView v = service.patchDesired(admin, "dk1", req("{\"valve\":1}", null));
        assertThat(v.version()).isEqualTo(1);
        assertThat(v.dispatch()).isEqualTo(ShadowDispatch.DEVICE_OFFLINE);
        assertThat(v.online()).isFalse();
        verify(downlink, never()).publish(any());
        verify(store, never()).markSent(anyLong(), anyLong(), any(), any());
    }

    @Test
    void downlinkFailureStillSucceedsWithRetryPending() throws Exception {
        org.mockito.Mockito.doThrow(new IllegalStateException("test: redis down")).when(downlink).publish(any());
        ShadowView v = service.patchDesired(admin, "dk1", req("{\"valve\":1}", null));
        assertThat(v.version()).isEqualTo(1);
        assertThat(v.dispatch()).isEqualTo(ShadowDispatch.RETRY_PENDING);
    }

    @Test
    void publishFiltersNonWritable() throws Exception {
        row = newRow(3, Map.of("temp", entry(F.numberNode(20.0), 2), "gone", entry(F.numberNode(1), 2),
                "valve", entry(F.numberNode(0), 3)));
        service.patchDesired(admin, "dk1", req("{\"powerLimit\":10}", 3L));
        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(sent.capture());
        JsonNode desired = JSON.readTree(sent.getValue().payload()).get("desired");
        assertThat(desired.fieldNames()).toIterable().containsExactlyInAnyOrder("valve", "powerLimit");
        // 存储中的不可写项保留
        assertThat(row.getDesired()).containsKeys("temp", "gone");
    }

    @Test
    void unchangedPatchDoesNotBumpVersion() throws Exception {
        row = newRow(2, Map.of("valve", entry(F.numberNode(1), 2), "powerLimit", entry(F.numberNode(60), 1)));
        // 库中读回的是 IntNode，新值规范化为 LongNode：按数值视为相同；清除不存在的项也不算修改
        ShadowView v = service.patchDesired(admin, "dk1", req("{\"valve\":1,\"powerLimit\":60,\"mode\":null}", 2L));
        assertThat(v.version()).isEqualTo(2);
        assertThat(v.dispatch()).isEqualTo(ShadowDispatch.UNCHANGED);
        verify(store, never()).saveDesired(anyLong(), any(), anyLong());
        verify(downlink, never()).publish(any());
    }

    @Test
    void clearsOnDeviceWithoutShadowDoNotCreateRow() throws Exception {
        ShadowView v = service.patchDesired(admin, "dk1", req("{\"valve\":null}", null));
        assertThat(v.version()).isZero();
        assertThat(v.dispatch()).isEqualTo(ShadowDispatch.UNCHANGED);
        verify(store, never()).lockOrCreate(anyLong(), anyLong());
    }

    @Test
    void clearWithNullRemovesEntry() throws Exception {
        row = newRow(2, Map.of("valve", entry(F.numberNode(1), 2), "powerLimit", entry(F.numberNode(60), 1)));
        ShadowView v = service.patchDesired(admin, "dk1", req("{\"valve\":null}", null));
        assertThat(v.version()).isEqualTo(3);
        assertThat(row.getDesired()).containsOnlyKeys("powerLimit");
        assertThat(row.getDesired().get("powerLimit").version()).isEqualTo(1);
    }

    @Test
    void nonWritablePropertyCanStillBeCleared() throws Exception {
        row = newRow(2, Map.of("temp", entry(F.numberNode(20.0), 2), "gone", entry(F.numberNode(1), 1)));
        ApiException e = assertThrows(ApiException.class,
                () -> service.patchDesired(admin, "dk1", req("{\"temp\":21.0}", null)));
        assertCode(e, HttpStatus.BAD_REQUEST, "PROPERTY_NOT_WRITABLE");
        ApiException unknown = assertThrows(ApiException.class,
                () -> service.patchDesired(admin, "dk1", req("{\"nope\":1}", null)));
        assertCode(unknown, HttpStatus.BAD_REQUEST, "PROPERTY_NOT_WRITABLE");
        assertThat(row.getVersion()).isEqualTo(2);

        ShadowView v = service.patchDesired(admin, "dk1", req("{\"temp\":null,\"gone\":null}", null));
        assertThat(v.version()).isEqualTo(3);
        assertThat(row.getDesired()).isEmpty();
    }

    @Test
    void validationOrderAndValueErrors() throws Exception {
        row = newRow(2, Map.of());
        // 不可写先于值不合格
        ApiException first = assertThrows(ApiException.class,
                () -> service.patchDesired(admin, "dk1", req("{\"temp\":1,\"valve\":9}", 99L)));
        assertCode(first, HttpStatus.BAD_REQUEST, "PROPERTY_NOT_WRITABLE");
        // 值不合格先于版本冲突
        ApiException value = assertThrows(ApiException.class,
                () -> service.patchDesired(admin, "dk1", req("{\"valve\":9,\"powerLimit\":101}", 99L)));
        assertThat(value.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(dev.conduit.server.web.TestErrorMessages.zh(value)).contains("属性 valve").contains("属性 powerLimit");
        ApiException conflict = assertThrows(ApiException.class,
                () -> service.patchDesired(admin, "dk1", req("{\"valve\":1}", 1L)));
        assertCode(conflict, HttpStatus.CONFLICT, "SHADOW_VERSION_CONFLICT");
        device.setStatus("DISABLED");
        ApiException disabled = assertThrows(ApiException.class,
                () -> service.patchDesired(admin, "dk1", req("{\"temp\":1}", null)));
        assertCode(disabled, HttpStatus.CONFLICT, "DEVICE_DISABLED");
        verify(store, never()).saveDesired(anyLong(), any(), anyLong());
    }

    @Test
    void tooManyPropertiesRejected() throws Exception {
        ObjectNode body = JSON.createObjectNode();
        for (int i = 0; i < 33; i++) {
            body.putNull("p" + i);
        }
        ApiException e = assertThrows(ApiException.class,
                () -> service.patchDesired(admin, "dk1", new PatchDesiredRequest(body, null)));
        assertCode(e, HttpStatus.BAD_REQUEST, "TOO_MANY_PROPERTIES");
        assertThrows(ApiException.class,
                () -> service.patchDesired(admin, "dk1", new PatchDesiredRequest(JSON.createObjectNode(), null)));
        assertThrows(ApiException.class,
                () -> service.patchDesired(admin, "dk1", new PatchDesiredRequest(JSON.readTree("[1]"), null)));
    }

    @Test
    void documentSizeLimit() throws Exception {
        // 64 个属性上限：已有 63 项，再加 2 项 → 400
        Map<String, DesiredEntry> many = new LinkedHashMap<>();
        for (int i = 0; i < 63; i++) {
            String id = "w" + i;
            model.put(id, new PropertySpec(id, id, DataType.INT, null, null, null, null, Map.of(), true));
            many.put(id, entry(F.numberNode(1), 1));
        }
        model.put("x1", new PropertySpec("x1", "x1", DataType.INT, null, null, null, null, Map.of(), true));
        model.put("x2", new PropertySpec("x2", "x2", DataType.INT, null, null, null, null, Map.of(), true));
        row = newRow(1, many);
        ApiException count = assertThrows(ApiException.class,
                () -> service.patchDesired(admin, "dk1", req("{\"x1\":1,\"x2\":2}", null)));
        assertCode(count, HttpStatus.BAD_REQUEST, "SHADOW_TOO_LARGE");
        assertThat(row.getVersion()).isEqualTo(1);

        // 16 KiB 上限：60 个 256 字符的文本
        Map<String, DesiredEntry> big = new LinkedHashMap<>();
        String text = "字".repeat(256);
        for (int i = 0; i < 30; i++) {
            String id = "t" + i;
            model.put(id, new PropertySpec(id, id, DataType.TEXT, null, null, null, null, Map.of(), true));
            big.put(id, entry(F.textNode(text), 1));
        }
        row = newRow(1, big);
        ObjectNode body = JSON.createObjectNode();
        for (int i = 30; i < 40; i++) {
            String id = "t" + i;
            model.put(id, new PropertySpec(id, id, DataType.TEXT, null, null, null, null, Map.of(), true));
            body.put(id, text);
        }
        ApiException bytes = assertThrows(ApiException.class,
                () -> service.patchDesired(admin, "dk1", new PatchDesiredRequest(body, null)));
        assertCode(bytes, HttpStatus.BAD_REQUEST, "SHADOW_TOO_LARGE");
        verify(store, never()).saveDesired(anyLong(), any(), anyLong());
    }

    @Test
    void resyncEmpty409() {
        ApiException none = assertThrows(ApiException.class, () -> service.resync(admin, "dk1"));
        assertCode(none, HttpStatus.CONFLICT, "SHADOW_EMPTY");
        row = newRow(3, Map.of());
        ApiException empty = assertThrows(ApiException.class, () -> service.resync(admin, "dk1"));
        assertCode(empty, HttpStatus.CONFLICT, "SHADOW_EMPTY");
        verify(downlink, never()).publish(any());
    }

    @Test
    void resyncWithOnlyNotWritableOrDeletedEntries409() {
        // temp 已不可写、gone 已从物模型删除：下发的文档里一个属性都没有，重新下发没有意义
        Map<String, DesiredEntry> desired = new LinkedHashMap<>();
        desired.put("temp", entry(F.numberNode(25.5), 2));
        desired.put("gone", entry(F.numberNode(1), 2));
        row = newRow(3, desired);

        ApiException e = assertThrows(ApiException.class, () -> service.resync(admin, "dk1"));

        assertCode(e, HttpStatus.CONFLICT, "SHADOW_EMPTY");
        verify(store, never()).saveDesired(anyLong(), any(), anyLong());
        verify(downlink, never()).publish(any());
    }

    @Test
    void resyncBumpsVersionKeepsValuesAndPublishes() throws Exception {
        row = newRow(3, Map.of("valve", entry(F.numberNode(1), 2)));
        row.setAckedVersion(3L);
        row.setLastSentVersion(3L);
        row.setSendAttempts(1);
        ShadowView v = service.resync(admin, "dk1");
        assertThat(v.version()).isEqualTo(4);
        assertThat(v.dispatch()).isEqualTo(ShadowDispatch.SENT);
        DesiredEntry e = row.getDesired().get("valve");
        assertThat(e.value()).isEqualTo(F.numberNode(1));
        assertThat(e.version()).isEqualTo(4);
        assertThat(e.updatedBy()).isEqualTo("someone");
        verify(downlink).publish(any());
    }

    @Test
    void logsDoNotContainValues() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(ShadowService.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        appenders.add(logs);

        service.patchDesired(admin, "dk1", req("{\"mode\":\"" + SECRET_VALUE + "\",\"powerLimit\":77}", null));
        service.resync(admin, "dk1");

        assertThat(logs.list).hasSize(2);
        for (ILoggingEvent event : logs.list) {
            assertThat(event.getLevel().toString()).isEqualTo("INFO");
            assertThat(event.getFormattedMessage()).contains("dk1").contains("ops-admin").contains("mode")
                    .doesNotContain(SECRET_VALUE).doesNotContain("77");
        }
    }
    // ---- 批量入口（V0.4-A3 spec 7）----

    @Test
    void patchForBatchChecksLeaseBeforeLockingShadow() throws Exception {
        row = newRow(5, Map.of());
        BatchContext ctx = new BatchContext(42L, admin, "runner-a");
        service.patchDesiredForBatch(ctx, "dk1", JSON.readTree("{\"valve\":1}"));
        var order = org.mockito.Mockito.inOrder(fence, store);
        order.verify(fence).hold(ctx);
        order.verify(store).lockOrCreate(1L, 11L);
        order.verify(store).saveDesired(anyLong(), any(), anyLong());
    }

    @Test
    void patchForBatchWithLostLeaseWritesNothing() throws Exception {
        row = newRow(5, Map.of());
        BatchContext ctx = new BatchContext(42L, admin, "runner-a");
        org.mockito.Mockito.doThrow(new BatchLeaseLostException(42L)).when(fence).hold(ctx);
        assertThatThrownBy(() -> service.patchDesiredForBatch(ctx, "dk1", JSON.readTree("{\"valve\":1}")))
                .isInstanceOf(BatchLeaseLostException.class);
        verify(store, never()).lockOrCreate(anyLong(), anyLong());
        verify(store, never()).saveDesired(anyLong(), any(), anyLong());
        verify(downlink, never()).publish(any());
    }

    @Test
    void patchForBatchIgnoresConcurrentVersion() throws Exception {
        row = newRow(5, Map.of("mode", entry(F.textNode("eco"), 5)));
        ShadowBatchOutcome out = service.patchDesiredForBatch(new BatchContext(42L, admin), "dk1",
                JSON.readTree("{\"valve\":1}"));
        assertThat(out.version()).isEqualTo(6);
        assertThat(out.online()).isTrue();
        assertThat(out.dispatch()).isEqualTo(ShadowDispatch.SENT);
        assertThat(row.getDesired()).containsKeys("mode", "valve");
    }

    @Test
    void patchForBatchStampsBatchJobId() throws Exception {
        online(false);
        row = newRow(2, Map.of("mode", entry(F.textNode("eco"), 2)));
        ShadowBatchOutcome out = service.patchDesiredForBatch(new BatchContext(42L, admin), "dk1",
                JSON.readTree("{\"valve\":1}"));
        assertThat(out.version()).isEqualTo(3);
        assertThat(out.online()).isFalse();
        assertThat(out.dispatch()).isEqualTo(ShadowDispatch.DEVICE_OFFLINE);
        DesiredEntry e = row.getDesired().get("valve");
        assertThat(e.batchJobId()).isEqualTo(42L);
        assertThat(e.updatedBy()).isEqualTo("ops-admin（批量 #42）");
        assertThat(e.version()).isEqualTo(3);
        assertThat(row.getDesired().get("mode").batchJobId()).isNull();
    }

    @Test
    void patchForBatchUnchangedReturnsCurrentVersion() throws Exception {
        row = newRow(4, Map.of("valve", entry(F.numberNode(1), 4)));
        ShadowBatchOutcome out = service.patchDesiredForBatch(new BatchContext(42L, admin), "dk1",
                JSON.readTree("{\"valve\":1}"));
        assertThat(out.version()).isEqualTo(4);
        assertThat(out.dispatch()).isEqualTo(ShadowDispatch.UNCHANGED);
        assertThat(out.online()).isTrue();
        verify(downlink, never()).publish(any());
    }

    @Test
    void patchForBatchStillThrowsValidationErrors() {
        ApiException e = assertThrows(ApiException.class, () -> service.patchDesiredForBatch(
                new BatchContext(42L, admin), "dk1", JSON.readTree("{\"temp\":1}")));
        assertCode(e, HttpStatus.BAD_REQUEST, "PROPERTY_NOT_WRITABLE");
        device.setStatus(Device.DISABLED);
        e = assertThrows(ApiException.class, () -> service.patchDesiredForBatch(
                new BatchContext(42L, admin), "dk1", JSON.readTree("{\"valve\":1}")));
        assertCode(e, HttpStatus.CONFLICT, "DEVICE_DISABLED");
    }

    @Test
    void singlePatchLeavesBatchJobIdNull() throws Exception {
        service.patchDesired(admin, "dk1", req("{\"valve\":1}", null));
        assertThat(row.getDesired().get("valve").batchJobId()).isNull();
        assertThat(row.getDesired().get("valve").updatedBy()).isEqualTo("ops-admin");
    }

    @Test
    void resyncKeepsBatchJobId() throws Exception {
        row = newRow(3, Map.of("valve", new DesiredEntry(F.numberNode(1), 1L, "a（批量 #9）", 3, 9L)));
        service.resync(admin, "dk1");
        assertThat(row.getDesired().get("valve").batchJobId()).isEqualTo(9L);
        assertThat(row.getDesired().get("valve").version()).isEqualTo(4);
    }

    @Test
    void desiredEntryWithoutBatchJobIdStillParses() throws Exception {
        DesiredEntry old = JSON.readValue("{\"value\":1,\"updatedAt\":5,\"updatedBy\":\"a\",\"version\":2}",
                DesiredEntry.class);
        assertThat(old.batchJobId()).isNull();
        assertThat(old.version()).isEqualTo(2);
        // 不带批量时写出的 JSON 与旧形状一致（不出现 batchJobId: null）
        assertThat(JSON.writeValueAsString(new DesiredEntry(F.numberNode(1), 5L, "a", 2)))
                .isEqualTo("{\"value\":1,\"updatedAt\":5,\"updatedBy\":\"a\",\"version\":2}");
        DesiredEntry withBatch = JSON.readValue(
                "{\"value\":1,\"updatedAt\":5,\"updatedBy\":\"a\",\"version\":2,\"batchJobId\":42}",
                DesiredEntry.class);
        assertThat(withBatch.batchJobId()).isEqualTo(42L);
    }

    /** 批量任务创建时的预校验：可写属性与值按同一规则规范化，不读写影子。 */
    @Test
    void validateDesiredNormalizesWithoutTouchingShadow() throws Exception {
        var out = service.validateDesired("pk1", JSON.readTree("{\"powerLimit\":80,\"mode\":null}"));
        assertThat(out.get("powerLimit").asInt()).isEqualTo(80);
        assertThat(out).containsKey("mode");
        assertThat(out.get("mode")).isNull();
        assertThatThrownBy(() -> service.validateDesired("pk1", JSON.readTree("{\"temp\":20}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PROPERTY_NOT_WRITABLE"));
        assertThatThrownBy(() -> service.validateDesired("pk1", JSON.readTree("{\"powerLimit\":101}")))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.validateDesired("pk1", JSON.readTree("{}"))).isInstanceOf(ApiException.class);
        verifyNoInteractions(store, downlink);
    }
}
