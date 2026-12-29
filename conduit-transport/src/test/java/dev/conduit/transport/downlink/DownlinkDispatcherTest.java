package dev.conduit.transport.downlink;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.conduit.common.bus.Delivery;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.bus.PublishResult;
import dev.conduit.common.command.CommandDispatch;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.common.command.DownlinkDelivery;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.transport.adapter.ProtocolAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * DownlinkDispatcher 单元测试：假下行总线（可预置认领与新读到的条目、可模拟出错）、记录上行报告的假总线、
 * 可编排结果的假适配器与固定时钟，测试直接调用 pollOnce。
 * 覆盖：无已连接身份时不读、正常发出、无订阅者、发送前过期与认领后过期、认领后重发、发布异常与上行写入失败不 ack、
 * 轮流使用多个适配器、单条失败不影响同批、读流异常不中断、生命周期相位与线程启停。
 */
class DownlinkDispatcherTest {

    static final long NOW = 1_764_000_000_000L;
    static final String GROUP = "conduit-transport-down";
    static final DownlinkProperties PROPS = new DownlinkProperties(true, GROUP, 32,
            Duration.ofMillis(20), Duration.ofSeconds(10));

    final FakeDownlinkBus bus = new FakeDownlinkBus();
    final RecordingUpBus up = new RecordingUpBus(bus.events);
    final List<ProtocolAdapter> connected = new CopyOnWriteArrayList<>();
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    final Logger logger = (Logger) LoggerFactory.getLogger(DownlinkDispatcher.class);
    DownlinkDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        logs.start();
        logger.addAppender(logs);
        dispatcher = new DownlinkDispatcher(bus, up, () -> List.copyOf(connected), "inst-1", PROPS,
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC), Duration.ofMillis(200));
    }

    @AfterEach
    void tearDown() {
        dispatcher.stop();
        logger.detachAppender(logs);
    }

    static DownlinkDelivery delivery(String id, String commandId, long expiresAt, long deliveryCount) {
        return new DownlinkDelivery(id, new DownlinkCommand(commandId, "pk1", "dk1", "down/service",
                "{\"id\":\"" + commandId + "\"}", expiresAt), deliveryCount);
    }

    @Test
    void doesNotReadOrClaimWithoutAConnectedAdapter() {
        bus.toRead.add(delivery("1-0", "c-1", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(bus.reads).isZero();
        assertThat(bus.claims).isZero();
        assertThat(bus.toRead).hasSize(1);
        assertThat(up.published).isEmpty();
    }

    @Test
    void publishesAndReportsSentBeforeAcking() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toRead.add(delivery("1-0", "c-1", NOW + 9_500, 1));

        dispatcher.pollOnce();

        assertThat(bus.groups).containsExactly(GROUP);
        assertThat(a.calls).singleElement().satisfies(c -> {
            assertThat(c.topic()).isEqualTo("conduit/pk1/dk1/down/service");
            assertThat(new String(c.payload(), StandardCharsets.UTF_8)).isEqualTo("{\"id\":\"c-1\"}");
            assertThat(c.expirySeconds()).isEqualTo(10);
        });
        assertReport(0, "c-1", CommandDispatch.Outcome.SENT, null);
        assertThat(bus.acked).containsExactly("1-0");
        assertThat(bus.events).containsExactly("claim", "read", "report c-1", "ack 1-0");
    }

    @Test
    void entryWithFullTopicIsPublishedToItAsIsAndReportedForTheChild() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        String payload = "{\"id\":\"c-1\",\"deviceKey\":\"dk1\"}";
        bus.toRead.add(new DownlinkDelivery("1-0", new DownlinkCommand("c-1", "pk1", "dk1", "down/service",
                payload, NOW + 10_000, DownlinkCommand.Kind.COMMAND, "conduit/gwpk/gw-1/down/sub/service"), 1));

        dispatcher.pollOnce();

        assertThat(a.calls).singleElement().satisfies(c -> {
            assertThat(c.topic()).isEqualTo("conduit/gwpk/gw-1/down/sub/service");
            assertThat(new String(c.payload(), StandardCharsets.UTF_8)).isEqualTo(payload);
        });
        // 发送报告仍按子设备与指令 id 回写
        assertReport(0, "c-1", CommandDispatch.Outcome.SENT, null);
        assertThat(up.published.getFirst().deviceKey()).isEqualTo("dk1");
        assertThat(bus.acked).containsExactly("1-0");
    }

    @Test
    void entryWithFullTopicWithoutSubscriberIsNotSent() {
        adapter(DispatchOutcome.NO_SUBSCRIBER);
        bus.toRead.add(new DownlinkDelivery("1-0", new DownlinkCommand("c-1", "pk1", "dk1", "down/service",
                "{}", NOW + 10_000, DownlinkCommand.Kind.COMMAND, "conduit/gwpk/gw-1/down/sub/service"), 1));

        dispatcher.pollOnce();

        assertReport(0, "c-1", CommandDispatch.Outcome.NOT_SENT, "NO_SUBSCRIBER");
        assertThat(bus.acked).containsExactly("1-0");
    }

    @Test
    void expirySecondsIsRoundedUpAndAtLeastOne() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toRead.add(delivery("1-0", "c-1", NOW + 1, 1));
        bus.toRead.add(delivery("2-0", "c-2", NOW + 2_000, 1));
        bus.toRead.add(delivery("3-0", "c-3", NOW + 2_001, 1));

        dispatcher.pollOnce();

        assertThat(a.calls).extracting(Call::expirySeconds).containsExactly(1L, 2L, 3L);
    }

    private static DownlinkDelivery shadowDelivery(String id, long expiresAt, long deliveryCount) {
        return new DownlinkDelivery(id, new DownlinkCommand("s-" + id, "pk1", "dk1", "down/shadow",
                "{\"version\":1}", expiresAt, DownlinkCommand.Kind.SHADOW), deliveryCount);
    }

    @Test
    void shadowEntryPublishesWithoutDispatchReport() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toRead.add(shadowDelivery("1-0", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(a.calls).singleElement()
                .satisfies(c -> assertThat(c.topic()).isEqualTo("conduit/pk1/dk1/down/shadow"));
        assertThat(up.published).isEmpty();
        assertThat(bus.acked).containsExactly("1-0");
    }

    @Test
    void shadowEntryWithoutSubscriberIsAckedWithoutReport() {
        adapter(DispatchOutcome.NO_SUBSCRIBER);
        bus.toRead.add(shadowDelivery("1-0", NOW + 10_000, 1));
        bus.toClaim.add(shadowDelivery("2-0", NOW + 10_000, 2));

        dispatcher.pollOnce();

        assertThat(up.published).isEmpty();
        assertThat(bus.acked).containsExactlyInAnyOrder("1-0", "2-0");
    }

    @Test
    void expiredShadowEntryIsAckedWithoutReport() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toRead.add(shadowDelivery("1-0", NOW, 1));
        bus.toClaim.add(shadowDelivery("2-0", NOW, 2));

        dispatcher.pollOnce();

        assertThat(a.calls).isEmpty();
        assertThat(up.published).isEmpty();
        assertThat(bus.acked).containsExactlyInAnyOrder("1-0", "2-0");
    }

    @Test
    void shadowEntryPublishFailureIsLeftPendingWithoutReport() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        // 无 PUBACK（超时）时不 ack、不报告，沿用指令条目的认领重试
        a.result = call -> new CompletableFuture<>();
        bus.toRead.add(shadowDelivery("1-0", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(up.published).isEmpty();
        assertThat(bus.acked).isEmpty();
    }

    private static DownlinkDelivery credentialDelivery(String id, long expiresAt, long deliveryCount) {
        return new DownlinkDelivery(id, new DownlinkCommand("r-" + id, "pk1", "dk1", "down/credential",
                "{\"ct\":\"x\"}", expiresAt, DownlinkCommand.Kind.CREDENTIAL), deliveryCount);
    }

    @Test
    void credentialEntryPublishesWithoutDispatchReport() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toRead.add(credentialDelivery("1-0", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(a.calls).singleElement()
                .satisfies(c -> assertThat(c.topic()).isEqualTo("conduit/pk1/dk1/down/credential"));
        assertThat(up.published).isEmpty();
        assertThat(bus.acked).containsExactly("1-0");
    }

    @Test
    void credentialWithoutSubscriberIsAckedWithoutReport() {
        adapter(DispatchOutcome.NO_SUBSCRIBER);
        bus.toRead.add(credentialDelivery("1-0", NOW + 10_000, 1));
        bus.toClaim.add(credentialDelivery("2-0", NOW + 10_000, 2));

        dispatcher.pollOnce();

        assertThat(up.published).isEmpty();
        assertThat(bus.acked).containsExactlyInAnyOrder("1-0", "2-0");
    }

    @Test
    void expiredCredentialIsAckedWithoutReport() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toRead.add(credentialDelivery("1-0", NOW, 1));
        bus.toClaim.add(credentialDelivery("2-0", NOW, 2));

        dispatcher.pollOnce();

        assertThat(a.calls).isEmpty();
        assertThat(up.published).isEmpty();
        assertThat(bus.acked).containsExactlyInAnyOrder("1-0", "2-0");
    }

    private static DownlinkDelivery otaDelivery(String id, long expiresAt, long deliveryCount) {
        return new DownlinkDelivery(id, new DownlinkCommand("o-" + id, "pk1", "dk1", "down/ota",
                "{\"url\":\"x\"}", expiresAt, DownlinkCommand.Kind.OTA), deliveryCount);
    }

    @Test
    void otaEntryPublishesWithoutDispatchReport() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toRead.add(otaDelivery("1-0", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(a.calls).singleElement()
                .satisfies(c -> assertThat(c.topic()).isEqualTo("conduit/pk1/dk1/down/ota"));
        assertThat(up.published).isEmpty();
        assertThat(bus.acked).containsExactly("1-0");
    }

    @Test
    void otaWithoutSubscriberIsAckedWithoutReport() {
        adapter(DispatchOutcome.NO_SUBSCRIBER);
        bus.toRead.add(otaDelivery("1-0", NOW + 10_000, 1));
        bus.toClaim.add(otaDelivery("2-0", NOW + 10_000, 2));

        dispatcher.pollOnce();

        assertThat(up.published).isEmpty();
        assertThat(bus.acked).containsExactlyInAnyOrder("1-0", "2-0");
    }

    @Test
    void expiredOtaIsAckedWithoutReport() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toRead.add(otaDelivery("1-0", NOW, 1));
        bus.toClaim.add(otaDelivery("2-0", NOW, 2));

        dispatcher.pollOnce();

        assertThat(a.calls).isEmpty();
        assertThat(up.published).isEmpty();
        assertThat(bus.acked).containsExactlyInAnyOrder("1-0", "2-0");
    }

    @Test
    void otaPublishFailureIsLeftPending() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        a.result = call -> new CompletableFuture<>();
        bus.toRead.add(otaDelivery("1-0", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(up.published).isEmpty();
        assertThat(bus.acked).isEmpty();
    }

    @Test
    void credentialPublishFailureIsLeftPending() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        a.result = call -> new CompletableFuture<>();
        bus.toRead.add(credentialDelivery("1-0", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(up.published).isEmpty();
        assertThat(bus.acked).isEmpty();
    }

    @Test
    void noSubscriberIsReportedAsNotSentAndAcked() {
        adapter(DispatchOutcome.NO_SUBSCRIBER);
        bus.toRead.add(delivery("1-0", "c-1", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertReport(0, "c-1", CommandDispatch.Outcome.NOT_SENT, "NO_SUBSCRIBER");
        assertThat(bus.acked).containsExactly("1-0");
    }

    @Test
    void aClaimedDeliveryWithNoSubscriberIsReportedAsUnknownNotNotSent() {
        // 前一个实例可能已发出并被设备收到（之后设备断开），无订阅者不能证明设备没执行
        adapter(DispatchOutcome.NO_SUBSCRIBER);
        bus.toClaim.add(delivery("1-0", "c-1", NOW + 10_000, 2));

        dispatcher.pollOnce();

        assertReport(0, "c-1", CommandDispatch.Outcome.UNKNOWN, "TAKEOVER_UNKNOWN");
        assertThat(bus.acked).containsExactly("1-0");
    }

    @Test
    void aFirstDeliveryThatHasAlreadyExpiredIsNotPublished() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toRead.add(delivery("1-0", "c-1", NOW, 1));

        dispatcher.pollOnce();

        assertThat(a.calls).isEmpty();
        assertReport(0, "c-1", CommandDispatch.Outcome.NOT_SENT, "EXPIRED_BEFORE_SEND");
        assertThat(bus.acked).containsExactly("1-0");
    }

    @Test
    void aClaimedDeliveryThatHasExpiredIsReportedAsUnknown() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toClaim.add(delivery("1-0", "c-1", NOW - 1, 2));

        dispatcher.pollOnce();

        assertThat(a.calls).isEmpty();
        assertReport(0, "c-1", CommandDispatch.Outcome.UNKNOWN, "TAKEOVER_UNKNOWN");
        assertThat(bus.acked).containsExactly("1-0");
    }

    @Test
    void aClaimedDeliveryThatHasNotExpiredIsPublishedAgain() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toClaim.add(delivery("1-0", "c-1", NOW + 5_000, 3));

        dispatcher.pollOnce();

        assertThat(a.calls).hasSize(1);
        assertReport(0, "c-1", CommandDispatch.Outcome.SENT, null);
        assertThat(bus.acked).containsExactly("1-0");
        assertThat(bus.lastClaimIdle).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void aPublishFailureIsNeitherReportedNorAcked() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        a.result = call -> CompletableFuture.failedFuture(new IllegalStateException("connection lost"));
        bus.toRead.add(delivery("1-0", "c-1", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(up.published).isEmpty();
        assertThat(bus.acked).isEmpty();
        assertThat(logs.list).anySatisfy(e -> assertThat(e.getLevel()).isEqualTo(Level.WARN));
    }

    @Test
    void aPublishThatNeverCompletesTimesOutWithoutAck() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        a.result = call -> new CompletableFuture<>();
        bus.toRead.add(delivery("1-0", "c-1", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(up.published).isEmpty();
        assertThat(bus.acked).isEmpty();
    }

    @Test
    void publishFailuresWarnOnceThenLogRecoveryAtInfo() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        a.result = call -> CompletableFuture.failedFuture(new IllegalStateException("connection lost"));
        bus.toRead.add(delivery("1-0", "c-1", NOW + 10_000, 1));
        bus.toRead.add(delivery("2-0", "c-2", NOW + 10_000, 1));
        dispatcher.pollOnce();

        a.result = call -> CompletableFuture.completedFuture(DispatchOutcome.SENT);
        bus.toRead.add(delivery("3-0", "c-3", NOW + 10_000, 1));
        dispatcher.pollOnce();

        assertThat(logs.list.stream().filter(e -> e.getLevel() == Level.WARN)).hasSize(1);
        assertThat(logs.list).anySatisfy(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.INFO);
            assertThat(e.getFormattedMessage()).contains("recovered");
        });
        assertThat(bus.acked).containsExactly("3-0");
    }

    @Test
    void anUpstreamWriteFailureIsNotAcked() {
        adapter(DispatchOutcome.SENT);
        up.failing = true;
        bus.toRead.add(delivery("1-0", "c-1", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(bus.acked).isEmpty();
    }

    @Test
    void entriesRotateAcrossConnectedAdapters() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        FakeAdapter b = adapter(DispatchOutcome.SENT);
        for (int i = 1; i <= 4; i++) {
            bus.toRead.add(delivery(i + "-0", "c-" + i, NOW + 10_000, 1));
        }

        dispatcher.pollOnce();

        assertThat(a.calls).hasSize(2);
        assertThat(b.calls).hasSize(2);
        assertThat(bus.acked).containsExactly("1-0", "2-0", "3-0", "4-0");
    }

    @Test
    void oneFailedEntryDoesNotAffectOthersInTheBatch() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        a.result = call -> call.topic().contains("bad")
                ? CompletableFuture.failedFuture(new IllegalStateException("boom"))
                : CompletableFuture.completedFuture(DispatchOutcome.SENT);
        bus.toRead.add(delivery("1-0", "c-1", NOW + 10_000, 1));
        bus.toRead.add(new DownlinkDelivery("2-0", new DownlinkCommand("c-2", "pk1", "bad", "down/service",
                "{}", NOW + 10_000), 1));
        bus.toRead.add(delivery("3-0", "c-3", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(bus.acked).containsExactly("1-0", "3-0");
        assertThat(up.published).extracting(m -> m.attributes().get("commandId")).containsExactly("c-1", "c-3");
    }

    @Test
    void anAdapterThatThrowsSynchronouslyDoesNotAffectOthers() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        a.result = call -> {
            if (call.topic().contains("bad")) {
                throw new IllegalStateException("boom");
            }
            return CompletableFuture.completedFuture(DispatchOutcome.SENT);
        };
        bus.toRead.add(new DownlinkDelivery("1-0", new DownlinkCommand("c-1", "pk1", "bad", "down/service",
                "{}", NOW + 10_000), 1));
        bus.toRead.add(delivery("2-0", "c-2", NOW + 10_000, 1));

        dispatcher.pollOnce();

        assertThat(bus.acked).containsExactly("2-0");
    }

    @Test
    void aBusErrorIsLoggedAndTheGroupIsEnsuredAgainNextTime() {
        adapter(DispatchOutcome.SENT);
        bus.failReads = true;

        dispatcher.pollOnce();
        assertThat(logs.list).anySatisfy(e -> assertThat(e.getLevel()).isEqualTo(Level.WARN));

        bus.failReads = false;
        bus.toRead.add(delivery("1-0", "c-1", NOW + 10_000, 1));
        dispatcher.pollOnce();

        assertThat(bus.groups).containsExactly(GROUP, GROUP);
        assertThat(bus.acked).containsExactly("1-0");
    }

    @Test
    void stopsBeforeTheIdentityAllocator() {
        assertThat(dispatcher.getPhase())
                .isGreaterThan(dev.conduit.transport.allocation.IdentityAllocator.PHASE);
    }

    @Test
    void theBackgroundThreadDispatchesUntilStopped() {
        adapter(DispatchOutcome.SENT);
        dispatcher.start();
        assertThat(dispatcher.isRunning()).isTrue();

        bus.toRead.add(delivery("1-0", "c-1", NOW + 10_000, 1));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(bus.acked).containsExactly("1-0"));

        dispatcher.stop();
        assertThat(dispatcher.isRunning()).isFalse();
        int reads = bus.reads;
        bus.toRead.add(delivery("2-0", "c-2", NOW + 10_000, 1));
        assertThat(bus.reads).isEqualTo(reads);
    }

    @Test
    void theBackgroundThreadSurvivesUnexpectedErrors() {
        adapter(DispatchOutcome.SENT);
        bus.throwError = true;
        dispatcher.start();
        await().atMost(Duration.ofSeconds(5)).until(() -> bus.reads >= 2);

        bus.throwError = false;
        bus.toRead.add(delivery("1-0", "c-1", NOW + 10_000, 1));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(bus.acked).containsExactly("1-0"));
    }

    private void assertReport(int index, String commandId, CommandDispatch.Outcome outcome, String reason) {
        RawMessage m = up.published.get(index);
        assertThat(m.type()).isEqualTo(MessageType.COMMAND_DISPATCH);
        assertThat(m.productKey()).isEqualTo("pk1");
        assertThat(m.deviceKey()).isEqualTo("dk1");
        CommandDispatch.Parsed p = CommandDispatch.parse(m);
        assertThat(p.commandId()).isEqualTo(commandId);
        assertThat(p.outcome()).isEqualTo(outcome);
        assertThat(p.reason()).isEqualTo(reason);
        assertThat(p.at()).isEqualTo(NOW);
    }

    private FakeAdapter adapter(DispatchOutcome outcome) {
        FakeAdapter a = new FakeAdapter("a" + connected.size());
        a.result = call -> CompletableFuture.completedFuture(outcome);
        connected.add(a);
        return a;
    }

    record Call(String topic, byte[] payload, long expirySeconds) {
    }

    /** 记录下发调用、按 result 返回结果的假适配器。 */
    static final class FakeAdapter implements ProtocolAdapter {
        final String name;
        final List<Call> calls = new CopyOnWriteArrayList<>();
        volatile Function<Call, CompletableFuture<DispatchOutcome>> result;

        FakeAdapter(String name) {
            this.name = name;
        }

        @Override
        public CompletableFuture<DispatchOutcome> publishDownlink(String topic, byte[] payload, long expirySeconds) {
            Call call = new Call(topic, payload, expirySeconds);
            calls.add(call);
            return result.apply(call);
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public void start(BooleanSupplier stillValid) {
        }

        @Override
        public void stop() {
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public boolean needsRestart() {
            return false;
        }
    }

    /** 内存版下行总线：认领与读取各取预置队列，记录调用顺序与 ack。 */
    static final class FakeDownlinkBus implements DownlinkBus {
        final List<DownlinkDelivery> toClaim = new CopyOnWriteArrayList<>();
        final List<DownlinkDelivery> toRead = new CopyOnWriteArrayList<>();
        final List<String> acked = new CopyOnWriteArrayList<>();
        final List<String> groups = new CopyOnWriteArrayList<>();
        final List<String> events = new CopyOnWriteArrayList<>();
        volatile int reads;
        volatile int claims;
        volatile boolean failReads;
        volatile boolean throwError;
        volatile Duration lastClaimIdle;

        @Override
        public String publish(DownlinkCommand command) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void ensureGroup(String group) {
            groups.add(group);
        }

        @Override
        public List<DownlinkDelivery> read(String group, String consumer, int count, Duration block) {
            reads++;
            events.add("read");
            if (throwError) {
                throw new AssertionError("unexpected error");
            }
            if (failReads) {
                throw new IllegalStateException("redis down");
            }
            // 逐条取出：先复制再 clear 会丢掉两步之间测试线程新加入的条目
            List<DownlinkDelivery> out = new ArrayList<>();
            while (!toRead.isEmpty()) {
                out.add(toRead.remove(0));
            }
            return out;
        }

        @Override
        public List<DownlinkDelivery> claimStale(String group, String consumer, Duration minIdle, int count) {
            claims++;
            lastClaimIdle = minIdle;
            events.add("claim");
            // 逐条取出：先复制再 clear 会丢掉两步之间测试线程新加入的条目
            List<DownlinkDelivery> out = new ArrayList<>();
            while (!toClaim.isEmpty()) {
                out.add(toClaim.remove(0));
            }
            return out;
        }

        @Override
        public void ack(String group, List<String> ids) {
            acked.addAll(ids);
            ids.forEach(id -> events.add("ack " + id));
        }
    }

    /** 只支持单条 publish 的上行总线替身，记录写入的下发结果；failing 时抛异常模拟写入失败。 */
    static final class RecordingUpBus implements MessageBus {
        final List<RawMessage> published = new CopyOnWriteArrayList<>();
        final List<String> events;
        volatile boolean failing;

        RecordingUpBus(List<String> events) {
            this.events = events;
        }

        @Override
        public String publish(RawMessage message) {
            if (failing) {
                throw new IllegalStateException("redis down");
            }
            published.add(message);
            events.add("report " + message.attributes().get("commandId"));
            return published.size() + "-0";
        }

        @Override
        public List<PublishResult> publish(List<RawMessage> messages) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void ensureGroup(String group) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Delivery> read(String group, String consumer, int count, Duration block) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Delivery> claimStale(String group, String consumer, Duration minIdle, int count) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void ack(String group, List<Delivery> deliveries) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void deadLetter(String group, Delivery delivery, String reason) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void recordDead(Delivery delivery, String reason, java.util.Map<String, String> details) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void recordRawDead(RawMessage raw, String reason, java.util.Map<String, String> details) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Delivery> range(String streamKey, String startId, String endId, int count) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<String> readableKeys() {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void dispatchReportUsesSameHolder() {
        // 发送报告走 MessageBus.publish(RawMessage)，由总线自己按调用时的布局写；这里确认每次报告都是一次独立的单条发布调用
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        bus.toRead.add(delivery("1-0", "c-1", NOW + 9_500, 1));
        bus.toRead.add(delivery("2-0", "c-2", NOW + 9_500, 1));

        dispatcher.pollOnce();

        assertThat(a.calls).hasSize(2);
        assertThat(up.published).hasSize(2);
        assertThat(up.published).extracting(m -> m.attributes().get("commandId")).containsExactly("c-1", "c-2");
        assertThat(up.published).allSatisfy(m -> assertThat(m.type()).isEqualTo(MessageType.COMMAND_DISPATCH));
    }

    private DownlinkDispatcher withKicker(DeviceKicker kicker) {
        dispatcher = new DownlinkDispatcher(bus, up, () -> List.copyOf(connected), "inst-1", PROPS,
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC), Duration.ofMillis(200), kicker);
        return dispatcher;
    }

    private static DownlinkDelivery disconnect(String id, long expiresAt) {
        return new DownlinkDelivery(id, dev.conduit.common.command.DisconnectRequest
                .toCommands("k", List.of("dk1", "dk2"), expiresAt).getFirst(), 1);
    }

    /** 断开条目：不发布消息、不写发送报告，断开成功后才 ack。 */
    @Test
    void disconnectEntryKicksDevicesThenAcks() {
        FakeAdapter a = adapter(DispatchOutcome.SENT);
        List<String> kicked = new CopyOnWriteArrayList<>();
        bus.toRead.add(disconnect("1-0", NOW + 1000));

        withKicker(kicked::addAll).pollOnce();

        await().untilAsserted(() -> assertThat(bus.acked).containsExactly("1-0"));
        assertThat(kicked).containsExactly("dk1", "dk2");
        assertThat(a.calls).isEmpty();
        assertThat(up.published).isEmpty();
    }

    /** 管理接口失败时不 ack 留给重试，且不耽误同批的设备指令。 */
    @Test
    void failedDisconnectStaysPendingAndDoesNotDelayCommands() throws Exception {
        adapter(DispatchOutcome.SENT);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var finished = new java.util.concurrent.CountDownLatch(1);
        bus.toRead.add(disconnect("1-0", NOW + 1000));
        bus.toRead.add(delivery("2-0", "c-1", NOW + 9_500, 1));

        withKicker(keys -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            finished.countDown();
            throw new IllegalStateException("EMQX down");
        }).pollOnce();

        assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(bus.acked).containsExactly("2-0"); // 断开还卡着，指令已经发出
        release.countDown();
        assertThat(finished.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        await().untilAsserted(() -> assertThat(logs.list).anySatisfy(e ->
                assertThat(e.getFormattedMessage()).contains("Disconnecting 2 device(s) failed")));
        assertThat(bus.acked).containsExactly("2-0");
    }

    /** 过期的断开请求放弃；没有配置管理接口时直接确认，条目不会一直堆着。 */
    @Test
    void expiredOrUnsupportedDisconnectIsAckedWithoutKicking() {
        adapter(DispatchOutcome.SENT);
        List<String> kicked = new CopyOnWriteArrayList<>();
        bus.toRead.add(disconnect("1-0", NOW));
        withKicker(kicked::addAll).pollOnce();
        bus.toRead.add(disconnect("2-0", NOW + 1000));
        withKicker(null).pollOnce();

        assertThat(bus.acked).containsExactly("1-0", "2-0");
        assertThat(kicked).isEmpty();
    }
}
