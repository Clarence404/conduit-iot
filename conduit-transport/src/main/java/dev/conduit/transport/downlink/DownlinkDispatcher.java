package dev.conduit.transport.downlink;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.command.CommandDispatch.Outcome;
import dev.conduit.common.command.CommandDispatch;
import dev.conduit.common.command.DisconnectRequest;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.common.command.DownlinkDelivery;
import dev.conduit.transport.adapter.ProtocolAdapter;
import dev.conduit.transport.allocation.IdentityAllocator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 下行指令分发器（V0.4-A1 spec 6.3）：以消费组读取下行流 {@code conduit:stream:down}，经本实例已连接的身份以 QoS 1
 * 发布到 {@code conduit/{pk}/{dk}/{topic}}（条目带完整 topic {@code fullTopic} 时原样发布到它，如经网关下发的
 * {@code conduit/{gwPk}/{gwDk}/down/sub/service}；V0.4-D），把结果（COMMAND_DISPATCH）写回上行流，写成功后才 ack 下行条目。
 *
 * <p>每轮：本实例没有已连接的身份时不读也不认领，条目留在流里给其他实例（不拿到手里再发不出去）；
 * 否则先认领空闲超过 claimIdle 的遗留条目，再读新条目，逐条顺序处理：
 * <ul>
 *   <li>已过 expiresAt：首次投递报 NOT_SENT(EXPIRED_BEFORE_SEND)；认领来的报 UNKNOWN(TAKEOVER_UNKNOWN)
 *       ——前一个实例可能已经发出，不能断言没执行。</li>
 *   <li>否则轮流选一个已连接的适配器发布，过期间隔为剩余时间向上取整（至少 1 秒）；PUBACK 成功报 SENT，
 *       无匹配订阅者时首次投递报 NOT_SENT(NO_SUBSCRIBER)，认领来的报 UNKNOWN(TAKEOVER_UNKNOWN)——前一个实例
 *       可能已经发出、设备收到后才断开；发布异常或 {@link #PUBLISH_TIMEOUT} 内无应答则不报、不 ack，
 *       条目留在待确认列表，空闲 claimIdle 后由任一实例认领再试（设备按 id 去重）。</li>
 *   <li>上行写入失败同样不 ack。单条的任何异常都不影响同批其他条目。</li>
 *   <li>影子条目（kind=SHADOW）：任何分支都不写发送报告；发布成功、无订阅者、已过期都直接 ack
 *       （影子靠设备上线或 server 重发补齐，不追踪投递结果）；发布异常或无 PUBACK 仍不 ack，留给认领重试。</li>
 *   <li>凭据条目（kind=CREDENTIAL）：处理同影子条目；payload 是密文，日志只记种类与条目 id。</li>
 *   <li>OTA 条目（kind=OTA）：处理同影子条目；payload 含一次性下载令牌，日志只记种类与条目 id。</li>
 *   <li>断开条目（kind=DISCONNECT，V0.8-D）：不发布消息，交给单独的线程调 {@link DeviceKicker}，成功后才 ack；
 *       失败不 ack，由认领重试到过期为止。单独一条线程是因为 EMQX 管理接口不可用时每次要等到超时，不能拖住设备指令。
 *       没有配置管理接口（kicker 为 null）时直接 ack。</li>
 * </ul>
 *
 * <p>线程：独立的单个平台守护线程 {@code transport-downlink}，与合批提交器、分配器线程不共享锁，下发不拖慢上行。
 * 循环每轮捕获 Throwable：意外错误（含 Error）只记日志、稍等后继续，不让唯一的线程静默死亡（同 SharedBatcher 的教训）。
 * 读流或认领失败（Redis 不可用、消费组被删）时下轮重新建组。
 *
 * <p>停止顺序：相位为默认相位 {@code Integer.MAX_VALUE}，高于 {@link IdentityAllocator#PHASE}，
 * Spring 按相位从高到低停止，所以本分发器先停，之后分配器才停适配器，不会向正在停止的适配器发布。
 * 停止时置标志、打断线程并有界等待；被打断的条目未 ack，由其他实例认领。
 *
 * <p>日志：每条 DEBUG 一行（指令 id、设备、结果），不记 payload；发布失败首次 WARN、之后 DEBUG，恢复时 INFO。
 */
public class DownlinkDispatcher implements SmartLifecycle {

    /** 等待一次发布的 PUBACK 的最长时间，超时按发布异常处理（不 ack）。 */
    static final Duration PUBLISH_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration STOP_JOIN_TIMEOUT = Duration.ofSeconds(5);
    private static final Logger log = LoggerFactory.getLogger(DownlinkDispatcher.class);

    private final DownlinkBus bus;
    private final MessageBus upBus;
    private final Supplier<List<ProtocolAdapter>> adapters;
    private final String consumer;
    private final DownlinkProperties props;
    private final Clock clock;
    private final Duration publishTimeout;

    private volatile boolean running;
    /** stop 已开始：不再处理批内剩余条目（留在待确认列表给其他实例认领），停止过程中的失败只记 DEBUG。 */
    private volatile boolean stopping;
    private Thread thread;

    // 以下字段只由分发线程（测试中为调用 pollOnce 的线程）读写
    private boolean groupReady;
    private long roundRobin;
    private boolean publishFailing;
    private boolean busFailing;

    /** 断开设备的实现，为 null 表示没有配置 EMQX 管理接口。 */
    private final DeviceKicker kicker;
    /** 断开条目的专用线程，按到达顺序执行；随分发器启停。 */
    private volatile ExecutorService kickExecutor;
    /** 已交给专用线程、还没有结果的条目：排队超过 claimIdle 时会被自己认领回来，不重复提交。 */
    private final Set<String> kicking = ConcurrentHashMap.newKeySet();
    private volatile boolean kickFailing;

    /**
     * @param bus      下行总线
     * @param upBus    上行总线，写下发结果
     * @param adapters 本实例当前已连接的适配器快照（生产为 {@link IdentityAllocator#connectedAdapters}）
     * @param consumer 消费者名，即 transport 的 instanceId
     * @param kicker   断开设备的实现；没有配置 EMQX 管理接口时为 null
     */
    public DownlinkDispatcher(DownlinkBus bus, MessageBus upBus, Supplier<List<ProtocolAdapter>> adapters,
                              String consumer, DownlinkProperties props, Clock clock, DeviceKicker kicker) {
        this(bus, upBus, adapters, consumer, props, clock, PUBLISH_TIMEOUT, kicker);
    }

    /** 测试用：可缩短发布等待时间。 */
    DownlinkDispatcher(DownlinkBus bus, MessageBus upBus, Supplier<List<ProtocolAdapter>> adapters,
                       String consumer, DownlinkProperties props, Clock clock, Duration publishTimeout) {
        this(bus, upBus, adapters, consumer, props, clock, publishTimeout, null);
    }

    /** 测试用：同上，另指定断开设备的实现。 */
    DownlinkDispatcher(DownlinkBus bus, MessageBus upBus, Supplier<List<ProtocolAdapter>> adapters,
                       String consumer, DownlinkProperties props, Clock clock, Duration publishTimeout,
                       DeviceKicker kicker) {
        this.bus = bus;
        this.upBus = upBus;
        this.adapters = adapters;
        this.consumer = consumer;
        this.props = props;
        this.clock = clock;
        this.publishTimeout = publishTimeout;
        this.kicker = kicker;
    }

    /** 启动分发线程，重复调用无效果。 */
    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        stopping = false;
        thread = Thread.ofPlatform().name("transport-downlink").daemon().start(this::loop);
        log.info("Downlink dispatcher started as consumer {} of group {}", consumer, props.group());
    }

    /**
     * 停止：置标志后先等线程自行退出（至多 block + 2 秒：进行中的读流与当前一条处理完），仍未退出再打断它
     * （唤醒发布等待）并至多再等 {@link #STOP_JOIN_TIMEOUT}。未处理或被打断的条目未 ack，由其他实例认领。
     */
    @Override
    public synchronized void stop() {
        stopping = true;
        running = false;
        ExecutorService kicks = kickExecutor;
        kickExecutor = null;
        if (kicks != null) {
            kicks.shutdownNow(); // 没执行的条目未 ack，由其他实例认领
        }
        Thread t = thread;
        thread = null;
        if (t == null) {
            return;
        }
        try {
            t.join(props.block().toMillis() + 2000);
            if (t.isAlive()) {
                t.interrupt();
                t.join(STOP_JOIN_TIMEOUT.toMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            log.warn("Downlink dispatcher thread did not exit within {}", STOP_JOIN_TIMEOUT);
        }
        log.info("Downlink dispatcher stopped");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** 默认相位，高于 {@link IdentityAllocator#PHASE}：先于分配器停止（见类注释）。 */
    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE;
    }

    /** 分发循环：没做事（无连接或读流失败）时睡 block 再试；任何 Throwable 只记日志，循环继续。 */
    private void loop() {
        while (running) {
            boolean worked;
            try {
                worked = poll();
            } catch (Throwable t) {
                log.error("Downlink dispatcher iteration failed unexpectedly; continuing", t);
                worked = false;
            }
            if (!worked && running) {
                try {
                    Thread.sleep(props.block().toMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** 执行一轮认领、读取与处理（测试直接调用；不睡眠）。 */
    void pollOnce() {
        poll();
    }

    /**
     * 一轮：无已连接适配器时直接返回 false（不读不认领）；读流或认领失败记日志、标记下轮重新建组并返回 false；
     * 否则逐条处理认领到与读到的条目并返回 true（读取本身已阻塞过，循环无需再睡）。
     */
    private boolean poll() {
        if (adapters.get().isEmpty()) {
            return false;
        }
        List<DownlinkDelivery> claimed;
        try {
            ensureGroup();
            claimed = bus.claimStale(props.group(), consumer, props.claimIdle(), props.batch());
        } catch (RuntimeException e) {
            busFailed(e);
            return false;
        }
        claimed.forEach(this::handleSafely);
        if (stopping) {
            return true;
        }
        List<DownlinkDelivery> fresh;
        try {
            fresh = bus.read(props.group(), consumer, props.batch(), props.block());
        } catch (RuntimeException e) {
            busFailed(e);
            return false;
        }
        busRecovered();
        fresh.forEach(this::handleSafely);
        return true;
    }

    private void ensureGroup() {
        if (!groupReady) {
            bus.ensureGroup(props.group());
            groupReady = true;
        }
    }

    /** 读流 / 认领失败：首次 WARN、之后 DEBUG；下轮重新建组（消费组可能随 Redis 数据丢失而消失）。 */
    private void busFailed(RuntimeException e) {
        groupReady = false;
        if (stopping) {
            log.debug("Reading the downlink stream failed during shutdown: {}", describe(e));
            return;
        }
        if (!busFailing) {
            busFailing = true;
            log.warn("Reading the downlink stream failed, will retry: {}", describe(e));
        } else {
            log.debug("Reading the downlink stream still failing: {}", describe(e));
        }
    }

    private void busRecovered() {
        if (busFailing) {
            busFailing = false;
            log.info("Reading the downlink stream recovered");
        }
    }

    /** 处理单条，任何运行时异常只记日志，不影响同批其他条目；停止开始后跳过（条目留给认领）。 */
    private void handleSafely(DownlinkDelivery d) {
        if (stopping) {
            return;
        }
        try {
            handle(d);
        } catch (RuntimeException e) {
            log.warn("Handling downlink entry {} ({} {}) failed, left pending: {}", d.id(), kind(d.command()),
                    d.command().commandId(), describe(e));
        }
    }

    /**
     * 处理一条：判过期或发布，得出结论后写上行再 ack；发布没有确定结论（异常、超时、无可用连接）时直接返回，不 ack。
     */
    private void handle(DownlinkDelivery d) {
        DownlinkCommand c = d.command();
        long now = clock.millis();
        if (c.kind() == DownlinkCommand.Kind.DISCONNECT) {
            disconnect(d, now);
            return;
        }
        Outcome outcome;
        String reason;
        long at = now;
        if (c.expiresAt() <= now) {
            if (d.deliveryCount() <= 1) {
                outcome = Outcome.NOT_SENT;
                reason = "EXPIRED_BEFORE_SEND";
            } else {
                // 认领来的条目：前一个实例可能已经发出，不能断言没执行
                outcome = Outcome.UNKNOWN;
                reason = "TAKEOVER_UNKNOWN";
            }
        } else {
            DispatchOutcome published = publish(c, now);
            if (published == null) {
                return;
            }
            if (published == DispatchOutcome.SENT) {
                outcome = Outcome.SENT;
                reason = null;
                at = clock.millis();
            } else if (d.deliveryCount() <= 1) {
                outcome = Outcome.NOT_SENT;
                reason = "NO_SUBSCRIBER";
            } else {
                // 认领来的条目：前一个实例可能已经发出、设备收到后才断开，此刻无订阅者不能证明没执行
                outcome = Outcome.UNKNOWN;
                reason = "TAKEOVER_UNKNOWN";
            }
        }
        if (c.kind() == DownlinkCommand.Kind.COMMAND) {
            upBus.publish(CommandDispatch.toMessage(c.productKey(), c.deviceKey(), c.commandId(), outcome, reason, at));
        }
        bus.ack(props.group(), List.of(d.id()));
        log.debug("Downlink {} {} to device {}: {}{} (entry {}, delivery {})", kind(c), c.commandId(), c.deviceKey(),
                outcome, reason == null ? "" : "/" + reason, d.id(), d.deliveryCount());
    }

    /**
     * 断开条目：过期或没有配置管理接口时直接 ack，否则交给专用线程。断不开的后果只是设备暂时还连着，
     * 它的上报仍会被 server 拒收，所以过期后放弃即可。
     */
    private void disconnect(DownlinkDelivery d, long now) {
        List<String> keys = DisconnectRequest.deviceKeys(d.command());
        if (kicker == null || keys.isEmpty() || d.command().expiresAt() <= now) {
            if (kicker != null && !keys.isEmpty()) {
                log.warn("Giving up disconnecting {} device(s), request {} expired", keys.size(), d.command().commandId());
            }
            bus.ack(props.group(), List.of(d.id()));
            return;
        }
        if (!kicking.add(d.id())) {
            return;
        }
        try {
            kicks().execute(() -> kick(d, keys));
        } catch (RuntimeException e) {
            kicking.remove(d.id());
            throw e;
        }
    }

    private synchronized ExecutorService kicks() {
        if (stopping) {
            throw new RejectedExecutionException("dispatcher is stopping");
        }
        if (kickExecutor == null) {
            kickExecutor = Executors.newSingleThreadExecutor(
                    Thread.ofPlatform().name("transport-kick").daemon().factory());
        }
        return kickExecutor;
    }

    /** 专用线程上执行一条：成功后 ack；失败首次 WARN、之后 DEBUG，条目留给认领重试。 */
    private void kick(DownlinkDelivery d, List<String> keys) {
        try {
            kicker.kick(keys);
            bus.ack(props.group(), List.of(d.id()));
            kickFailing = false;
            log.info("Disconnected {} device(s) no longer allowed, request {}", keys.size(), d.command().commandId());
        } catch (RuntimeException e) {
            if (!stopping && !kickFailing) {
                kickFailing = true;
                log.warn("Disconnecting {} device(s) failed, will retry until the request expires: {}", keys.size(),
                        describe(e));
            } else {
                log.debug("Disconnecting {} device(s) failed again: {}", keys.size(), describe(e));
            }
        } finally {
            kicking.remove(d.id());
        }
    }

    /**
     * 轮流选一个已连接的适配器发布，等待 PUBACK 至多 publishTimeout。topic 取条目的 fullTopic，缺省按后缀拼出。
     *
     * @return broker 的结论；没有确定结论（无可用连接、异常、超时、被打断）时返回 null
     */
    private DispatchOutcome publish(DownlinkCommand c, long now) {
        List<ProtocolAdapter> connected = adapters.get();
        if (connected.isEmpty()) {
            publishFailed(c, "no connected identity");
            return null;
        }
        ProtocolAdapter adapter = connected.get((int) Math.floorMod(roundRobin++, (long) connected.size()));
        // 条目带完整 topic（经网关下发的子设备条目，V0.4-D）时原样发布；否则按旧规则由本设备与后缀拼出
        String topic = c.fullTopic() != null ? c.fullTopic()
                : "conduit/" + c.productKey() + "/" + c.deviceKey() + "/" + c.topic();
        long expirySeconds = Math.max(1, (c.expiresAt() - now + 999) / 1000);
        try {
            CompletableFuture<DispatchOutcome> future = adapter.publishDownlink(topic,
                    c.payload().getBytes(StandardCharsets.UTF_8), expirySeconds);
            DispatchOutcome outcome = future.get(publishTimeout.toMillis(), TimeUnit.MILLISECONDS);
            publishRecovered();
            return outcome;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            publishFailed(c, "interrupted");
        } catch (ExecutionException e) {
            publishFailed(c, adapter.name() + ": " + describe(e.getCause()));
        } catch (TimeoutException e) {
            publishFailed(c, adapter.name() + ": no PUBACK within " + publishTimeout);
        } catch (RuntimeException e) {
            publishFailed(c, adapter.name() + ": " + describe(e));
        }
        return null;
    }

    /** 发布失败：首次 WARN、之后 DEBUG；条目不 ack，空闲 claimIdle 后被认领再试。 */
    private void publishFailed(DownlinkCommand c, String problem) {
        if (stopping) {
            log.debug("Publishing downlink {} {} interrupted by shutdown: {}", kind(c), c.commandId(), problem);
            return;
        }
        if (!publishFailing) {
            publishFailing = true;
            log.warn("Publishing downlink {} {} to device {} failed, left pending for retry: {}",
                    kind(c), c.commandId(), c.deviceKey(), problem);
        } else {
            log.debug("Publishing downlink {} {} to device {} failed again: {}", kind(c), c.commandId(),
                    c.deviceKey(), problem);
        }
    }

    private void publishRecovered() {
        if (publishFailing) {
            publishFailing = false;
            log.info("Publishing downlink entries recovered");
        }
    }

    /** 日志用的条目种类：{@code command}（设备指令）、{@code shadow}（影子期望值）或 {@code credential}（凭据轮换）。 */
    private static String kind(DownlinkCommand c) {
        return switch (c.kind()) {
            case SHADOW -> "shadow";
            case CREDENTIAL -> "credential";
            case OTA -> "ota";
            case DISCONNECT -> "disconnect";
            case COLLECTOR -> "collector";
            default -> "command";
        };
    }

    private static String describe(Throwable e) {
        return e == null ? "unknown" : e.getClass().getSimpleName() + ": " + e.getMessage();
    }
}
