package dev.conduit.server.pipeline;

import dev.conduit.common.bus.Delivery;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.command.CommandDispatch;
import dev.conduit.common.message.MessageType;
import dev.conduit.server.collector.CollectorMessage;
import dev.conduit.server.collector.CollectorUplinkHandler;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.UplinkVia;
import dev.conduit.server.command.CommandReplyParser;
import dev.conduit.server.command.CommandStatusUpdater;
import dev.conduit.server.credential.CredentialAckHandler;
import dev.conduit.server.credential.CredentialAckParser;
import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.device.gateway.DownlinkRoute;
import dev.conduit.server.device.gateway.GatewayPresenceCascade.Disconnect;
import dev.conduit.server.device.gateway.GatewayPresenceCascade;
import dev.conduit.server.ota.OtaInformHandler.InformItem;
import dev.conduit.server.ota.OtaInformHandler;
import dev.conduit.server.ota.OtaMessage;
import dev.conduit.server.ota.OtaMessageParser;
import dev.conduit.server.ota.OtaProgressHandler;
import dev.conduit.server.pipeline.TelemetryIngestor.Prepared;
import dev.conduit.server.pipeline.codec.DecoderRegistry;
import dev.conduit.server.overview.UplinkStats;
import dev.conduit.server.presence.PresenceHandler;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.presence.PresenceStore.DataSeen;
import dev.conduit.server.shadow.ShadowMessage;
import dev.conduit.server.shadow.ShadowMessageParser;
import dev.conduit.server.shadow.ShadowUplinkHandler;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.telemetry.TelemetryPoint;
import dev.conduit.server.telemetry.TelemetryWriter;
import dev.conduit.server.telemetry.WriteResult;
import dev.conduit.server.thingmodel.ThingModelCache;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 处理一批投递：属性消息交给 {@link TelemetryIngestor}（解码 → 校验 → 写 InfluxDB → 写最新值），本类只负责消费侧的事——
 * 死信、ACK 与在线状态。被剔除的测点另写一条 FIELD_REJECTED 死信记录。不可恢复的错误进死信（并 ACK）；
 * 下游不可用时由 {@link Backoff} 原地无上限退避重试，未处理的投递保持未 ACK，之后由认领机制重新投递。
 * 属性数据落库并 ACK 后，按数据来源批量把设备标记为在线（尽力而为，失败不影响 ACK；规则见 PresenceStore）。
 * 指令回执（COMMAND_REPLY）与 transport 的发送报告（COMMAND_DISPATCH）在本批属性写库并 ACK 之后，逐条交给
 * {@link CommandStatusUpdater} 改写指令状态，租户取自身份缓存（不信任消息内容）。指令状态在 PostgreSQL：可恢复错误不原地重试，
 * 该条保持未 ACK 等认领重投，PostgreSQL 故障不阻塞遥测入库（见 {@link #processCommands}）。
 * 设备影子报文（SHADOW，V0.4-A2）与指令消息走同一路径与规则：本批属性 ACK 之后交给 {@link ShadowUplinkHandler}，
 * 可恢复错误不 ACK、等认领重投，不合法进死信 INVALID_SHADOW。上线事件（PRESENCE_CONNECTED）的在线状态写入并 ACK 之后，
 * 在批末触发影子补发（尽力而为，失败只记 WARN，见 {@link #triggerShadowOnConnect}）；同一批里该设备影子 {@code get} 确实下发了文档的
 * 不再补发（get 已下发当前版本）；被节流的 get 不算，补发照常。
 * 凭据轮换确认（CREDENTIAL_ACK，V0.4-B）同样与指令消息同组、同规则：属性 ACK 之后交给 {@link CredentialAckHandler}，
 * 可恢复错误不 ACK、等认领重投，不合法进死信 INVALID_CREDENTIAL_ACK，找不到轮换进 UNKNOWN_ROTATION。
 * OTA 上报（OTA，V0.4-C）同组同规则：{@code progress} 在逐条循环中交给 {@link OtaProgressHandler}（找不到升级进 UNKNOWN_UPGRADE）；
 * {@code inform} 先收集，循环结束后一次交给 {@link OtaInformHandler#applyAll}（集中重连时每台都会发，每租户每批固定两条语句），
 * 成功才 ACK 这些投递，可恢复错误全部不 ACK、等认领重投；不合法进死信 INVALID_OTA。
 * 未处理的消息类型进死信 UNSUPPORTED_TYPE。
 * 经网关拆出的子设备消息（带 {@code gateway} 属性，V0.4-D）：子设备与网关的身份随本批一起批量预取，属性、上下线、回执与影子
 * 每条经 {@link GatewayBinding} 校验绑定（下线豁免），不合格进死信 SUB_DEVICE_NOT_BOUND，只影响该条；通过后 productKey
 * 取子设备身份，与直连同路处理，在线状态的来源记为 {@code gateway:{gwDk}}。直连消息的行为不变。
 * 重复投递由 InfluxDB 同 ts 覆盖与最新值按 ts 比较吸收；指令状态改写只在允许的源状态下生效，同样幂等。
 */
@Component
public class PipelineProcessor {

    private static final Logger log = LoggerFactory.getLogger(PipelineProcessor.class);

    private UplinkStats uplinkStats;

    /** 阶段耗时的指标名；各阶段以 stage 标签区分。 */
    static final String STAGE_METRIC = "conduit.pipeline.stage";
    /**
     * 串行阶段：identity 批量查设备身份、influx 写时序库、latest 更新最新值、ack 确认，
     * total 为整批处理总耗时。total 减去四个子阶段即解码与校验等纯 CPU 开销。
     */
    static final List<String> STAGES = List.of("total", "identity", "decode", "influx", "latest", "ack");

    /**
     * 已通过解码与校验、等待批量写库的属性消息：原投递、处理结果与数据来源。
     *
     * @param seen    写回在线状态用的接收时间与来源
     * @param gateway HTTP 代报时网关自己的一次，否则为 null
     */
    private record PendingProperty(Delivery delivery, Prepared prepared, DataSeen seen, GatewaySeen gateway) {
    }

    /** 用 HTTP 代报的网关自己也算上报过一次（V1.1-A）；其他情况为 null。 */
    private record GatewaySeen(String deviceKey, DataSeen seen) {
    }

    /** 等本批属性写库并 ACK 之后再处理的指令、影子、凭据确认与 OTA 消息（COMMAND_REPLY / COMMAND_DISPATCH / SHADOW / CREDENTIAL_ACK / OTA）。 */
    private record PendingCommand(Delivery delivery, RawMessage message) {
    }

    /** 直连断开事件（筛出是网关的才级联，级联写出成功才确认，见 {@link #splitGatewayDisconnects}、{@link #processCascades}）。 */
    private record PendingCascade(Delivery delivery, Disconnect disconnect) {
    }

    /** 已取得可信身份、等逐条循环结束后按批处理的 OTA inform。 */
    private record PendingInform(Delivery delivery, InformItem item) {
    }

    /** 指令状态更新是否处于连续可恢复失败中（各 worker 共用，用于首次 WARN、恢复 INFO）。 */
    private final java.util.concurrent.atomic.AtomicBoolean commandsFailing =
            new java.util.concurrent.atomic.AtomicBoolean();
    /** 上线补发的身份查询是否处于连续失败中（首次 WARN、之后 DEBUG、恢复 INFO）。 */
    private final java.util.concurrent.atomic.AtomicBoolean shadowTriggerFailing =
            new java.util.concurrent.atomic.AtomicBoolean();
    /** 网关掉线级联是否处于连续可恢复失败中（首次 WARN、之后 DEBUG、恢复 INFO）。 */
    private final java.util.concurrent.atomic.AtomicBoolean cascadeFailing =
            new java.util.concurrent.atomic.AtomicBoolean();

    private CollectorUplinkHandler collectors;
    private final MessageBus bus;
    private final PipelineProperties props;
    private final TelemetryIngestor ingestor;
    private final PresenceHandler presenceHandler;
    private final PresenceStore presence;
    private final CommandStatusUpdater commands;
    private final ShadowUplinkHandler shadows;
    private final CredentialAckHandler credentials;
    private final OtaProgressHandler otaProgress;
    private final OtaInformHandler otaInforms;
    private final MeterRegistry meters;
    private final Backoff backoff;
    /** 网关掉线级联（V0.4-D）；为 null 时不级联（只供不关心网关的旧单元测试）。 */
    private final GatewayPresenceCascade cascade;
    /** 入库端到端延迟 Timer，构造时解析一次并复用，避免每条消息查注册表。 */
    private final Timer ingestLatency;
    /**
     * 每批各阶段耗时，按 stage 标签分开，构造时建好复用。
     *
     * <p>为什么需要：入库吞吐约等于「每批条数 ÷ 每批耗时」，而每批耗时由若干串行阶段相加
     * （流水线是单条虚拟线程，阶段之间不并发）。只有分阶段计时才能回答「吞吐上不去是卡在
     * 等 InfluxDB 刷盘，还是卡在 Redis，还是批根本没攒满」。
     *
     * <p><b>total 只在含属性数据的批上记录。</b>上下线事件会产生大量近乎零耗时的微批
     * （600 台设备每轮连断即数千个事件），把它们算进 total 会让 total 的均值远低于其子阶段，
     * 相减得出负的「其余」——2026-10-29 首次测量就栽在这个分母不一致上。
     * 此前只能靠 DEBUG 日志读到写库耗时，但同类里还有逐条 DEBUG，高负载下开启日志本身就会
     * 把被测对象拖慢，测到的不是真实耗时——所以必须用指标而不是日志。
     */
    private final Map<String, Timer> stageTimers;
    /**
     * 每批的投递条数分布。与阶段耗时配合才能解释吞吐：批没攒满时吞吐受到达率限制（不是系统到顶），
     * 批攒满了才说明受 batch-size 或下游限制。
     */
    private final DistributionSummary batchSize;
    /** 当前时间（毫秒）来源，生产为系统时钟，测试可替换以构造时钟漂移。 */
    private final LongSupplier clock;

    @Autowired
    public PipelineProcessor(MessageBus bus, PipelineProperties props, TelemetryIngestor ingestor,
                             PresenceHandler presenceHandler, PresenceStore presence, CommandStatusUpdater commands,
                             ShadowUplinkHandler shadows, CredentialAckHandler credentials,
                             OtaProgressHandler otaProgress, OtaInformHandler otaInforms, MeterRegistry meters,
                             GatewayPresenceCascade cascade) {
        this(bus, props, ingestor, presenceHandler, presence, commands, shadows, credentials, otaProgress, otaInforms,
                meters,
                Backoff.unlimited(Duration.ofSeconds(1), Duration.ofSeconds(30)), System::currentTimeMillis, cascade);
    }

    /** 注入采集程序报文的处理（V1.1-B）；测试直接构造时没有。 */
    @Autowired
    void setCollectors(CollectorUplinkHandler collectors) {
        this.collectors = collectors;
    }

    /** 注入上报条数统计（首页用）；测试直接构造时没有。 */
    @Autowired
    void setUplinkStats(UplinkStats uplinkStats) {
        this.uplinkStats = uplinkStats;
    }

    /** 可指定退避策略的构造器（供另外两个构造器委托）。 */
    PipelineProcessor(MessageBus bus, PipelineProperties props, TelemetryIngestor ingestor,
                      PresenceHandler presenceHandler, PresenceStore presence, CommandStatusUpdater commands,
                      ShadowUplinkHandler shadows, CredentialAckHandler credentials,
                      OtaProgressHandler otaProgress, OtaInformHandler otaInforms, MeterRegistry meters,
                      Backoff backoff, LongSupplier clock, GatewayPresenceCascade cascade) {
        this.clock = clock;
        this.cascade = cascade;
        this.ingestLatency = Timer.builder("conduit.pipeline.ingest.latency")
                .description("属性消息从 transport 收到到写入时序库并更新最新值的耗时（仅实时消费，不含重放）")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(60))
                .register(meters);
        this.stageTimers = STAGES.stream().collect(Collectors.toMap(s -> s, s -> Timer.builder(STAGE_METRIC)
                .tag("stage", s)
                .description("流水线每批各阶段耗时；total 为整批处理总耗时，其余为其中的串行子阶段")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(60))
                .register(meters)));
        this.batchSize = DistributionSummary.builder("conduit.pipeline.batch.size")
                .description("每批从总线读到的投递条数")
                .publishPercentileHistogram()
                .register(meters);
        this.bus = bus;
        this.props = props;
        this.ingestor = ingestor;
        this.presenceHandler = presenceHandler;
        this.presence = presence;
        this.commands = commands;
        this.shadows = shadows;
        this.credentials = credentials;
        this.otaProgress = otaProgress;
        this.otaInforms = otaInforms;
        this.meters = meters;
        this.backoff = backoff;
    }

    /**
     * 测试构造器：沿用提取 TelemetryIngestor 之前的协作者列表，内部自行组装 ingestor 与快速退避，
     * 这样既能单独 mock 各协作者，又不必在测试里重复装配。
     */
    PipelineProcessor(MessageBus bus, PipelineProperties props, DeviceIdentityLookup identities,
                      ThingModelCache thingModels, DecoderRegistry decoders, PresenceHandler presenceHandler,
                      TelemetryWriter writer, LatestValueStore latest, PresenceStore presence,
                      CommandStatusUpdater commands, ShadowUplinkHandler shadows, CredentialAckHandler credentials,
                      OtaProgressHandler otaProgress, OtaInformHandler otaInforms,
                      MeterRegistry meters, Duration initialBackoff, Duration maxBackoff) {
        this(bus, props, new TelemetryIngestor(identities, thingModels, decoders, writer, latest, meters),
                presenceHandler, presence, commands, shadows, credentials, otaProgress, otaInforms, meters,
                Backoff.unlimited(initialBackoff, maxBackoff), System::currentTimeMillis, null);
    }

    /** 测试构造器：额外指定网关掉线级联。 */
    PipelineProcessor(MessageBus bus, PipelineProperties props, DeviceIdentityLookup identities,
                      ThingModelCache thingModels, DecoderRegistry decoders, PresenceHandler presenceHandler,
                      TelemetryWriter writer, LatestValueStore latest, PresenceStore presence,
                      CommandStatusUpdater commands, ShadowUplinkHandler shadows, CredentialAckHandler credentials,
                      OtaProgressHandler otaProgress, OtaInformHandler otaInforms,
                      MeterRegistry meters, Duration initialBackoff, Duration maxBackoff,
                      GatewayPresenceCascade cascade) {
        this(bus, props, new TelemetryIngestor(identities, thingModels, decoders, writer, latest, meters),
                presenceHandler, presence, commands, shadows, credentials, otaProgress, otaInforms, meters,
                Backoff.unlimited(initialBackoff, maxBackoff), System::currentTimeMillis, cascade);
    }

    /** 测试构造器：额外指定时钟，用于构造 transport 与 server 时钟漂移的场景。 */
    PipelineProcessor(MessageBus bus, PipelineProperties props, DeviceIdentityLookup identities,
                      ThingModelCache thingModels, DecoderRegistry decoders, PresenceHandler presenceHandler,
                      TelemetryWriter writer, LatestValueStore latest, PresenceStore presence,
                      CommandStatusUpdater commands, ShadowUplinkHandler shadows, CredentialAckHandler credentials,
                      OtaProgressHandler otaProgress, OtaInformHandler otaInforms,
                      MeterRegistry meters, Duration initialBackoff, Duration maxBackoff, LongSupplier clock) {
        this(bus, props, new TelemetryIngestor(identities, thingModels, decoders, writer, latest, meters),
                presenceHandler, presence, commands, shadows, credentials, otaProgress, otaInforms, meters,
                Backoff.unlimited(initialBackoff, maxBackoff), clock, null);
    }

    /**
     * 处理一批投递：逐条分流，在线/离线消息处理后统一 ACK，属性消息攒成一批后统一写库，指令消息在最后处理。
     * 直连断开事件经 Redis 网关 Key 集合筛出网关，网关的断开在属性写库之后做掉线级联（V0.4-D），级联写出成功才 ACK
     * （见 {@link #processCascades}）；普通设备的断开照旧在批末 ACK、不查数据库。
     * 每条投递的去向：投递次数超过 maxDeliveries 进 MAX_DELIVERY_EXCEEDED；信封损坏进 MALFORMED_ENVELOPE；
     * EVENT 暂不支持、未处理的类型，进 UNSUPPORTED_TYPE；影子报文不合法进 INVALID_SHADOW；凭据确认不合法进 INVALID_CREDENTIAL_ACK、
     * 找不到轮换进 UNKNOWN_ROTATION；OTA 上报不合法进 INVALID_OTA、进度找不到升级进 UNKNOWN_UPGRADE；
     * 回执不合法进 INVALID_REPLY，发送报告字段不合法进 MALFORMED_ENVELOPE，
     * 找不到对应指令进 UNKNOWN_COMMAND；经网关的子设备消息绑定不合格进 SUB_DEVICE_NOT_BOUND；DecodeException 按其原因进死信；其他运行时异常只让该条进 PROCESSING_ERROR，
     * 不影响同批其他消息。
     *
     * @throws ProcessingAbortedException 线程在退避重试中被中断；已读取但未处理的投递保持未 ACK，之后重新认领
     */
    public void process(List<Delivery> batch) {
        long batchStart = System.nanoTime();
        batchSize.record(batch.size());
        log.debug("Processing batch of {} deliveries", batch.size());
        // 上下线与指令消息：逐条处理成功后在批末一次 ACK
        List<Delivery> immediateAcks = new ArrayList<>();
        List<PendingProperty> properties = new ArrayList<>();
        List<PendingCommand> commandMessages = new ArrayList<>();
        List<PendingCascade> directDisconnects = new ArrayList<>();
        // 本批经绑定校验确认的网关（子设备 login / 属性），批内登记进网关 Key 集合，使它们之后的断开会级联
        Set<String> verifiedGateways = new LinkedHashSet<>();
        Set<String> connected = new LinkedHashSet<>();
        Map<String, DeviceIdentity> known = timed("identity", () -> prefetchIdentities(batch));

        long decodeStart = System.nanoTime();
        for (Delivery delivery : batch) {
            if (delivery.deliveryCount() > props.maxDeliveries()) {
                dead(delivery, DeadReason.MAX_DELIVERY_EXCEEDED);
                continue;
            }
            RawMessage message;
            try {
                message = delivery.message();
            } catch (IllegalArgumentException e) {
                dead(delivery, DeadReason.MALFORMED_ENVELOPE);
                continue;
            }
            try {
                switch (message.type()) {
                    case PROPERTY -> properties.add(new PendingProperty(delivery,
                            backoff.run("lookup", () -> prepareProperty(delivery, message, known, verifiedGateways)),
                            seen(message, message.deviceKey(), known), gatewaySeen(message, known)));
                    case PRESENCE_CONNECTED, PRESENCE_DISCONNECTED -> {
                        log.debug("Presence message {}: deviceKey={} type={}", delivery.id(), message.deviceKey(),
                                message.type());
                        OptionalLong cascadeAt = backoff.run("presence",
                                () -> handlePresence(message, known, verifiedGateways));
                        if (cascadeAt.isPresent()) {
                            // 直连断开：批末筛出网关，网关的等级联写出子设备下线后再确认（见 processCascades）
                            directDisconnects.add(new PendingCascade(delivery,
                                    new Disconnect(message.deviceKey(), cascadeAt.getAsLong())));
                        } else {
                            immediateAcks.add(delivery);
                        }
                        meters.counter("conduit.pipeline.processed", "type", "presence").increment();
                        if (message.type() == MessageType.PRESENCE_CONNECTED) {
                            connected.add(message.deviceKey());
                        }
                    }
                    // 指令、影子、凭据确认与 OTA 消息先收集，等本批属性写库并 ACK 之后再处理（见 processCommands）
                    case COMMAND_REPLY, COMMAND_DISPATCH, SHADOW, CREDENTIAL_ACK, OTA, COLLECTOR ->
                            commandMessages.add(new PendingCommand(delivery, message));
                    case EVENT -> dead(delivery, DeadReason.UNSUPPORTED_TYPE);
                    // 兜底：以后给 MessageType 加了类型却忘了在这里处理时进死信、不静默丢弃（信封里本版本不认识的类型名在解析时就进 MALFORMED_ENVELOPE）
                    default -> dead(delivery, DeadReason.UNSUPPORTED_TYPE);
                }
            } catch (DecodeException e) {
                log.debug("Dead-lettering {}: {} {}", delivery.id(), e.reason(), e.getMessage());
                dead(delivery, e.reason(), e.details());
            } catch (ProcessingAbortedException e) {
                throw e;
            } catch (RuntimeException e) {
                log.error("Unexpected failure processing delivery {}", delivery.id(), e);
                dead(delivery, DeadReason.PROCESSING_ERROR);
            }
        }

        stageTimers.get("decode").record(System.nanoTime() - decodeStart, TimeUnit.NANOSECONDS);

        registerGateways(verifiedGateways);
        List<PendingCascade> cascades = splitGatewayDisconnects(directDisconnects, immediateAcks);
        ack(immediateAcks);
        if (!properties.isEmpty()) {
            writeProperties(properties);
            // 只在含属性数据的批上记录 total，保证与各子阶段分母一致（见 stageTimers 的说明）。
            // 中途抛出时不记录：半截的耗时混进百分位只会误导，宁可少一个样本。
            stageTimers.get("total").record(System.nanoTime() - batchStart, TimeUnit.NANOSECONDS);
        }
        processCascades(cascades);
        Set<String> servedGets = new java.util.HashSet<>();
        processCommands(commandMessages, known, servedGets);
        // 本批 get 确实下发了的设备不再做上线补发（再补发只会重复）。被节流的 get 不算：上次下发可能发给了已失效的连接而丢失，
        // 上线补发（RECONNECT，比较读到的 last_sent_at、不看节流与退避）照常进行
        connected.removeAll(servedGets);
        triggerShadowOnConnect(connected, known);
    }

    /**
     * 上线事件的影子补发（spec 6.2 第 2 条）：在本批在线状态写入并 ACK、属性与指令处理之后调用，尽力而为。
     * 取可信身份（属性预取里有的直接用，其余一次批量查询，不退避），跳过停用设备与停用租户，按租户分组交给
     * {@link ShadowUplinkHandler#onConnected(long, Map)}。任何失败只记日志（首次 WARN、之后 DEBUG、恢复 INFO），
     * 不抛出——在线状态与 ACK 早已完成，补发由重发清扫与设备 {@code get} 兜底。
     */
    private void triggerShadowOnConnect(Set<String> connected, Map<String, DeviceIdentity> known) {
        if (connected.isEmpty()) {
            return;
        }
        try {
            Map<String, DeviceIdentity> identities = new java.util.HashMap<>();
            Set<String> missing = new LinkedHashSet<>();
            for (String deviceKey : connected) {
                DeviceIdentity identity = known == null ? null : known.get(deviceKey);
                if (identity != null) {
                    identities.put(deviceKey, identity);
                } else {
                    missing.add(deviceKey);
                }
            }
            if (!missing.isEmpty()) {
                identities.putAll(ingestor.findIdentities(missing));
            }
            Map<Long, Map<String, String>> byTenant = new LinkedHashMap<>();
            for (DeviceIdentity identity : identities.values()) {
                if (identity.enabled() && identity.tenantActive()) {
                    byTenant.computeIfAbsent(identity.tenantId(), t -> new LinkedHashMap<>())
                            .put(identity.deviceKey(), identity.productKey());
                }
            }
            byTenant.forEach(shadows::onConnected);
            if (shadowTriggerFailing.compareAndSet(true, false)) {
                log.info("Shadow on-connect trigger recovered");
            }
        } catch (RuntimeException e) {
            if (shadowTriggerFailing.compareAndSet(false, true)) {
                log.warn("Shadow on-connect trigger skipped for {} device(s), sweeper or device get will resend: {}",
                        connected.size(), e.toString());
            } else {
                log.debug("Shadow on-connect trigger still failing for {} device(s): {}", connected.size(),
                        e.toString());
            }
        }
    }

    /**
     * 处理本批的指令消息（属性写库并 ACK 之后才调用），成功的一次 ACK。
     *
     * <p>为什么放在最后、且不原地重试：指令状态在 PostgreSQL，遥测在 InfluxDB / Redis。若在批内对数据库原地退避，
     * PostgreSQL 故障期间任何一条回执都会让本 worker 的遥测入库停摆。因此可恢复错误（数据库不可用、乐观并发连续失败、
     * 身份查询暂时失败）只让该条保持未 ACK、不进死信，空闲后由现有认领机制重投（消耗投递次数；超过上限即进
     * MAX_DELIVERY_EXCEEDED，指令由清扫记为 TIMED_OUT）。解析错误、找不到设备 / 指令照旧进死信；其他意外错误进 PROCESSING_ERROR。
     * OTA {@code inform} 在逐条循环中只解析、取身份并收集，循环结束后一次交给 {@link OtaInformHandler#applyAll}：成功才 ACK
     * 这些投递；可恢复错误时全部不 ACK（计入 deferred）；意外错误时全部进 PROCESSING_ERROR。
     * 日志：可恢复失败首次 WARN、之后 DEBUG，恢复时 INFO（多个 worker 共用一个标志）。
     *
     * @param known      属性的批量身份预取结果（可能为 null，或不含只发指令消息的设备）
     * @param servedGets 输出：本批 {@code get} 确实下发了文档的设备 Key（调用方据此跳过同批的上线补发；被节流的不算）
     */
    private void processCommands(List<PendingCommand> pending, Map<String, DeviceIdentity> known,
                                 Set<String> servedGets) {
        if (pending.isEmpty()) {
            return;
        }
        Map<String, DeviceIdentity> identities = new java.util.HashMap<>();
        RuntimeException lookupFailure = null;
        boolean lookupEach = false;
        try {
            identities.putAll(commandIdentities(pending, known));
        } catch (RuntimeException e) {
            if (Backoff.isRecoverable(e)) {
                lookupFailure = e;
            } else {
                // 不可恢复（如某设备的查询永久失败）：退回逐条查询，使失败只影响出错的那一条
                log.warn("Batch identity lookup for command messages failed, falling back to per-message lookup: {}",
                        e.toString());
                lookupEach = true;
            }
        }
        List<Delivery> acks = new ArrayList<>();
        List<PendingInform> informs = new ArrayList<>();
        int deferred = 0;
        RuntimeException lastRecoverable = lookupFailure;
        for (PendingCommand item : pending) {
            Delivery delivery = item.delivery();
            RawMessage message = item.message();
            try {
                if (lookupFailure != null && !GatewayBinding.hasIdentities(message, identities)) {
                    // 身份查询暂时失败：先做解析，格式错误照旧进死信；格式正确的留给重投
                    validateCommand(message);
                    deferred++;
                    continue;
                }
                if (lookupEach && !GatewayBinding.hasIdentities(message, identities)) {
                    Set<String> keys = new LinkedHashSet<>();
                    GatewayBinding.collectKeys(message, keys);
                    identities.putAll(ingestor.findIdentities(keys));
                }
                // 经网关的回执 / 影子逐条校验绑定（不合格抛 SUB_DEVICE_NOT_BOUND），之后按子设备身份与直连同路处理
                message = GatewayBinding.verify(message, identities);
                String type;
                if (message.type() == MessageType.SHADOW) {
                    if (handleShadow(message, identities)) {
                        servedGets.add(message.deviceKey());
                    }
                    type = "shadow";
                } else if (message.type() == MessageType.COMMAND_REPLY) {
                    handleReply(message, identities);
                    type = "command_reply";
                } else if (message.type() == MessageType.CREDENTIAL_ACK) {
                    handleCredentialAck(message, identities);
                    type = "credential_ack";
                } else if (message.type() == MessageType.OTA) {
                    InformItem inform = handleOta(message, identities);
                    if (inform != null) {
                        // inform 循环结束后按批处理，成功才 ACK
                        informs.add(new PendingInform(delivery, inform));
                        continue;
                    }
                    type = "ota_progress";
                } else if (message.type() == MessageType.COLLECTOR) {
                    DeviceIdentity identity = commandIdentity(message, identities);
                    collectors.handle(identity.tenantId(), identity.deviceKey(), CollectorMessage.parse(message.payload()));
                    type = "collector";
                } else {
                    handleDispatch(message, identities);
                    type = "command_dispatch";
                }
                acks.add(delivery);
                meters.counter("conduit.pipeline.processed", "type", type).increment();
            } catch (DecodeException e) {
                log.debug("Dead-lettering {}: {} {}", delivery.id(), e.reason(), e.getMessage());
                dead(delivery, e.reason(), e.details());
            } catch (ProcessingAbortedException e) {
                throw e;
            } catch (RuntimeException e) {
                if (Backoff.isRecoverable(e)) {
                    deferred++;
                    lastRecoverable = e;
                } else {
                    log.error("Unexpected failure processing delivery {}", delivery.id(), e);
                    dead(delivery, DeadReason.PROCESSING_ERROR);
                }
            }
        }
        if (!informs.isEmpty()) {
            try {
                otaInforms.applyAll(informs.stream().map(PendingInform::item).toList());
                informs.forEach(i -> acks.add(i.delivery()));
                meters.counter("conduit.pipeline.processed", "type", "ota_inform").increment(informs.size());
            } catch (ProcessingAbortedException e) {
                throw e;
            } catch (RuntimeException e) {
                if (Backoff.isRecoverable(e)) {
                    deferred += informs.size();
                    lastRecoverable = e;
                } else {
                    log.error("Unexpected failure applying {} OTA inform(s)", informs.size(), e);
                    informs.forEach(i -> dead(i.delivery(), DeadReason.PROCESSING_ERROR));
                }
            }
        }
        ack(acks);
        if (deferred > 0) {
            if (commandsFailing.compareAndSet(false, true)) {
                log.warn("Command / shadow / credential / OTA update failed for {} message(s), left unacked for redelivery: {}",
                        deferred, String.valueOf(lastRecoverable));
            } else {
                log.debug("Command / shadow / credential / OTA update still failing, {} message(s) left unacked: {}", deferred,
                        String.valueOf(lastRecoverable));
            }
        } else if (!acks.isEmpty() && commandsFailing.compareAndSet(true, false)) {
            log.info("Command / shadow / credential / OTA updates recovered");
        }
    }

    /**
     * 指令消息设备（经网关的另含网关）的可信身份：属性预取里已有的直接用，其余一次批量查询
     * （不退避；可恢复错误抛给调用方，使这些消息留待重投）。
     */
    private Map<String, DeviceIdentity> commandIdentities(List<PendingCommand> pending,
                                                          Map<String, DeviceIdentity> known) {
        Map<String, DeviceIdentity> result = new java.util.HashMap<>();
        Set<String> missing = new LinkedHashSet<>();
        for (PendingCommand item : pending) {
            Set<String> keys = new LinkedHashSet<>();
            GatewayBinding.collectKeys(item.message(), keys);
            for (String key : keys) {
                DeviceIdentity identity = known == null ? null : known.get(key);
                if (identity != null) {
                    result.put(key, identity);
                } else {
                    missing.add(key);
                }
            }
        }
        if (!missing.isEmpty()) {
            result.putAll(ingestor.findIdentities(missing));
        }
        return result;
    }

    /** 只解析不改写：身份暂时查不到时用来先把格式错误的指令消息分拣进死信。 */
    private static void validateCommand(RawMessage message) {
        if (message.type() == MessageType.SHADOW) {
            ShadowMessageParser.parse(message.payload());
        } else if (message.type() == MessageType.COMMAND_REPLY) {
            CommandReplyParser.parse(message.payload());
        } else if (message.type() == MessageType.CREDENTIAL_ACK) {
            CredentialAckParser.parse(message.payload());
        } else if (message.type() == MessageType.OTA) {
            OtaMessageParser.parse(message.payload());
        } else if (message.type() == MessageType.COLLECTOR) {
            CollectorMessage.parse(message.payload());
        } else {
            parseDispatch(message);
        }
    }

    /**
     * 设备回执：解析（不合法抛 INVALID_REPLY）→ 取可信身份 → 按指令 id + 设备 + 租户改写状态（不退避）。
     * 找不到指令抛 UNKNOWN_COMMAND（含伪造他人指令 id、指令随设备删除）。
     */
    private void handleReply(RawMessage message, Map<String, DeviceIdentity> identities) {
        CommandReplyParser.Reply reply = CommandReplyParser.parse(message.payload());
        DeviceIdentity identity = commandIdentity(message, identities);
        if (!commands.applyReply(identity.tenantId(), identity.deviceKey(), reply)) {
            throw new DecodeException(DeadReason.UNKNOWN_COMMAND, reply.id());
        }
    }

    /**
     * 凭据轮换确认：解析（不合法抛 INVALID_CREDENTIAL_ACK）→ 取可信身份（查不到抛 UNKNOWN_DEVICE）→ 按租户 + 设备 + id 改写轮换
     * （不退避；可恢复错误抛给调用方）。找不到轮换抛 UNKNOWN_ROTATION（含伪造他人轮换 id、轮换随设备删除）。
     * 不检查设备 / 租户是否停用：停用与退役时进行中的轮换已被取消，确认只会落在已结束的轮换上、不改字段。
     */
    private void handleCredentialAck(RawMessage message, Map<String, DeviceIdentity> identities) {
        CredentialAckParser.CredentialAck ack = CredentialAckParser.parse(message.payload());
        DeviceIdentity identity = commandIdentity(message, identities);
        if (!credentials.apply(identity.tenantId(), identity.deviceKey(), ack)) {
            throw new DecodeException(DeadReason.UNKNOWN_ROTATION, ack.id());
        }
    }

    /**
     * OTA 上报：解析（不合法抛 INVALID_OTA）→ 取可信身份（查不到抛 UNKNOWN_DEVICE）。{@code progress} 立即按租户 + 设备 + id 改写升级
     * （不退避；可恢复错误抛给调用方；找不到升级抛 UNKNOWN_UPGRADE，含伪造他人升级 id、升级随设备删除）；{@code inform} 只返回待按批处理的条目。
     * 不检查设备 / 租户是否停用（同凭据确认）：退役与停用时进行中的升级已被取消，进度只会落在已结束的升级上、不改字段；
     * inform 只记录设备上报的版本事实。
     *
     * @return inform 的待处理条目；progress 返回 null
     */
    private InformItem handleOta(RawMessage message, Map<String, DeviceIdentity> identities) {
        OtaMessage parsed = OtaMessageParser.parse(message.payload());
        DeviceIdentity identity = commandIdentity(message, identities);
        return switch (parsed) {
            case OtaMessage.Inform inform -> {
                if (identity.deviceId() == null) {
                    // 身份均由 DeviceIdentityMapper 带出设备 id；缺失说明数据异常，按意外错误进 PROCESSING_ERROR
                    throw new IllegalStateException("device id missing in identity of " + identity.deviceKey());
                }
                yield new InformItem(identity.tenantId(), identity.deviceId(), identity.deviceKey(), inform.version());
            }
            case OtaMessage.Progress progress -> {
                if (!otaProgress.apply(identity.tenantId(), identity.deviceKey(), progress)) {
                    throw new DecodeException(DeadReason.UNKNOWN_UPGRADE, progress.id());
                }
                yield null;
            }
        };
    }

    /**
     * 设备影子报文：解析（不合法抛 INVALID_SHADOW）→ 取可信身份（查不到抛 UNKNOWN_DEVICE）→ 停用租户 / 设备进死信
     * （影子报文可能触发下发，与属性上报同样拒收）→ 交给 {@link ShadowUplinkHandler#handle}（不退避；可恢复错误抛给调用方）。
     *
     * @return 是否为确实下发了文档的 {@code get}（同批同一设备的上线补发据此跳过；被节流的 get 返回 false）
     */
    private boolean handleShadow(RawMessage message, Map<String, DeviceIdentity> identities) {
        ShadowMessage parsed = ShadowMessageParser.parse(message.payload());
        DeviceIdentity identity = commandIdentity(message, identities);
        if (!identity.tenantActive()) {
            throw new DecodeException(DeadReason.TENANT_DISABLED, message.deviceKey());
        }
        if (!identity.enabled()) {
            throw new DecodeException(DeadReason.DEVICE_DISABLED, message.deviceKey());
        }
        return shadows.handle(identity.tenantId(), identity.productKey(), identity.deviceKey(), parsed,
                getSource(message, identities));
    }

    /**
     * 影子报文的来源路由（V0.4-D spec 8，{@code get} 据此回复）：直连为 DIRECT；经网关为该网关，productKey 取已通过绑定校验的
     * 网关可信身份（不取 transport 写的 gatewayProductKey 属性）。
     */
    private static DownlinkRoute getSource(RawMessage message, Map<String, DeviceIdentity> identities) {
        String gatewayKey = GatewayBinding.gatewayKey(message);
        if (gatewayKey == null) {
            return DownlinkRoute.DIRECT;
        }
        DeviceIdentity gateway = identities.get(gatewayKey);
        if (gateway == null) {
            // verify 已确认网关身份存在；缺失说明数据异常，按意外错误进 PROCESSING_ERROR
            throw new IllegalStateException("gateway identity missing for " + gatewayKey);
        }
        return DownlinkRoute.viaGateway(gateway.productKey(), gatewayKey);
    }

    /**
     * transport 的发送报告：解析 attributes（不合法抛 MALFORMED_ENVELOPE）→ 取可信身份 → 改写状态（不退避）。
     * 找不到指令的处理同 {@link #handleReply}。
     */
    private void handleDispatch(RawMessage message, Map<String, DeviceIdentity> identities) {
        CommandDispatch.Parsed parsed = parseDispatch(message);
        DeviceIdentity identity = commandIdentity(message, identities);
        if (!commands.applyDispatch(identity.tenantId(), identity.deviceKey(), parsed)) {
            throw new DecodeException(DeadReason.UNKNOWN_COMMAND, parsed.commandId());
        }
    }

    private static CommandDispatch.Parsed parseDispatch(RawMessage message) {
        try {
            return CommandDispatch.parse(message);
        } catch (IllegalArgumentException e) {
            throw new DecodeException(DeadReason.MALFORMED_ENVELOPE, "invalid command dispatch report");
        }
    }

    /**
     * 指令消息的可信身份，查不到设备抛 UNKNOWN_DEVICE。不检查设备 / 租户是否停用：回执与发送报告只改写已有指令的状态，
     * 不产生新数据。
     */
    private static DeviceIdentity commandIdentity(RawMessage message, Map<String, DeviceIdentity> identities) {
        DeviceIdentity identity = identities.get(message.deviceKey());
        if (identity == null) {
            throw new DecodeException(DeadReason.UNKNOWN_DEVICE, message.deviceKey());
        }
        return identity;
    }

    /** 给一个阶段计时并返回其结果；阶段抛出时不记录样本（半截耗时会污染百分位）。 */
    private <T> T timed(String stage, Supplier<T> action) {
        long start = System.nanoTime();
        T result = action.get();
        stageTimers.get(stage).record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        return result;
    }

    /**
     * 先扫一遍本批，把 PROPERTY 消息的 deviceKey 去重后一次批量查出（一次 MGET，未命中的才回源数据库），
     * 把每条消息一次 Redis GET 降为每批一次往返。超限、信封损坏等稍后会被死信的投递不参与。
     * 经网关的消息（V0.4-D）另加网关 Key，经网关的上下线也在这里查（绑定校验需要子设备与网关的身份）。
     * 指令消息的设备不在这里查：这里原地退避，只发指令消息的设备若缓存未命中、恰逢 PostgreSQL 故障，会拖住遥测入库；
     * 它们在属性写完后由 {@link #processCommands} 另查（不退避）。
     * 可恢复错误原地退避重试；不可恢复的错误（如某设备的数据库查询永久失败）不能拖垮整批，
     * 此时返回 null，由 {@link #prepareProperty} 退回逐条查询，使失败只影响出错的那一条。
     */
    private Map<String, DeviceIdentity> prefetchIdentities(List<Delivery> batch) {
        Set<String> deviceKeys = new LinkedHashSet<>();
        for (Delivery delivery : batch) {
            if (delivery.deliveryCount() > props.maxDeliveries()) {
                continue;
            }
            try {
                RawMessage message = delivery.message();
                if (message.type() == MessageType.PROPERTY) {
                    GatewayBinding.collectKeys(message, deviceKeys);
                } else if (isPresence(message) && GatewayBinding.gatewayKey(message) != null) {
                    // 经网关的上下线要校验绑定，与属性一起预取（可恢复错误同样原地退避）；直连上下线不查身份
                    GatewayBinding.collectKeys(message, deviceKeys);
                }
            } catch (IllegalArgumentException e) {
                // 信封损坏，主循环会进 MALFORMED_ENVELOPE
            }
        }
        if (deviceKeys.isEmpty()) {
            return Map.of();
        }
        try {
            return backoff.run("lookup", () -> ingestor.findIdentities(deviceKeys));
        } catch (ProcessingAbortedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Batch identity lookup failed, falling back to per-message lookup: {}", e.toString());
            return null;
        }
    }

    /**
     * 解码并校验一条属性消息：批量取得的身份里没有该设备即 UNKNOWN_DEVICE（与逐条查不到时一致）；
     * known 为 null（批量查询失败）时退回逐条查询。经网关且通过绑定校验的，把网关 Key 记入 verifiedGateways。
     */
    private Prepared prepareProperty(Delivery delivery, RawMessage message, Map<String, DeviceIdentity> known,
                                     Set<String> verifiedGateways) {
        String gatewayKey = GatewayBinding.gatewayKey(message);
        if (gatewayKey != null) {
            // 经网关：先校验绑定（不合格 SUB_DEVICE_NOT_BOUND），productKey 换成子设备身份的值，再按直连规则解码
            Map<String, DeviceIdentity> ids = known != null ? known : lookupOne(message);
            RawMessage verified = GatewayBinding.verify(message, ids);
            verifiedGateways.add(gatewayKey);
            return ingestor.prepare(delivery.id(), verified, IngestSource.LIVE, ids.get(verified.deviceKey()));
        }
        if (known == null) {
            return ingestor.prepare(delivery.id(), message, IngestSource.LIVE);
        }
        DeviceIdentity identity = known.get(message.deviceKey());
        if (identity == null) {
            throw new DecodeException(DeadReason.UNKNOWN_DEVICE, message.deviceKey());
        }
        return ingestor.prepare(delivery.id(), message, IngestSource.LIVE, identity);
    }

    /** 批量预取失败（known 为 null）时逐条查一条消息需要的身份（设备，经网关的另加网关）。 */
    private Map<String, DeviceIdentity> lookupOne(RawMessage message) {
        Set<String> keys = new LinkedHashSet<>();
        GatewayBinding.collectKeys(message, keys);
        return ingestor.findIdentities(keys);
    }

    /**
     * 处理一条上下线消息。直连（EMQX 事件）交给 {@link PresenceHandler#handle}，不查身份，行为与 V0.4-D 之前相同。
     * 经网关（V0.4-D spec 6.3 / 7）：先校验绑定（下线只要求同租户，见 {@link GatewayBinding}），上线时子设备停用 / 退役进
     * DEVICE_DISABLED（停用的设备不应显示在线；下线不拦），再以来源 {@code gateway:{gwDk}}、平台接收时间写在线状态。
     * 身份取批量预取结果，预取失败时逐条查；查询的可恢复错误由调用方的退避原地重试，该条不 ACK、不进死信。
     *
     * 经网关的上线通过绑定校验后把网关 Key 记入 verifiedGateways（下线豁免绑定校验，不算确认）。
     *
     * @return 直连断开事件（启用了级联时）返回其事件时间，无论在线状态是否写入（级联不要求生效，见
     *         {@link GatewayPresenceCascade}）；其余为 empty
     */
    private OptionalLong handlePresence(RawMessage message, Map<String, DeviceIdentity> known,
                                        Set<String> verifiedGateways) {
        String gatewayKey = GatewayBinding.gatewayKey(message);
        if (gatewayKey == null) {
            long eventTime = presenceHandler.handle(message);
            return cascade != null && message.type() == MessageType.PRESENCE_DISCONNECTED
                    ? OptionalLong.of(eventTime) : OptionalLong.empty();
        }
        Map<String, DeviceIdentity> ids = known != null ? known : lookupOne(message);
        RawMessage verified = GatewayBinding.verify(message, ids);
        if (verified.type() == MessageType.PRESENCE_CONNECTED && !ids.get(verified.deviceKey()).enabled()) {
            throw new DecodeException(DeadReason.DEVICE_DISABLED, verified.deviceKey());
        }
        if (verified.type() == MessageType.PRESENCE_CONNECTED) {
            verifiedGateways.add(gatewayKey);
        }
        presenceHandler.handleGateway(verified, gatewayKey);
        return OptionalLong.empty();
    }

    /**
     * 把本批经绑定校验确认的网关登记进网关 Key 集合（{@link GatewayPresenceCascade#registerGateways}，一次 SADD）。
     * 在 ACK 之前进行：可恢复错误原地退避（与在线状态同一个 Redis），批中断时整批重投、重新登记。
     * 子设备的「经网关在线」在本批循环里已写入，登记晚几毫秒；这段窗口内同一网关在别的 worker 上断开且这是它第一次出现时，
     * 那次断开不会级联（只可能发生在网关第一批子设备消息期间）。意外错误记 ERROR，不影响本批。
     */
    private void registerGateways(Set<String> verifiedGateways) {
        if (cascade == null || verifiedGateways.isEmpty()) {
            return;
        }
        try {
            backoff.run("gateway registry", () -> {
                cascade.registerGateways(verifiedGateways);
                return null;
            });
        } catch (ProcessingAbortedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Failed to register {} gateway key(s), their disconnects will not cascade until the next "
                    + "sub-device message", verifiedGateways.size(), e);
        }
    }

    /**
     * 把直连断开事件按网关 Key 集合（Redis，一次 SMISMEMBER，<b>不查数据库</b>）分开：不是网关的加入 immediateAcks（批末确认），
     * 是网关的返回、交给 {@link #processCascades}。可恢复错误原地退避（与在线状态同一个 Redis）；意外错误记 ERROR、全部按普通设备确认。
     */
    private List<PendingCascade> splitGatewayDisconnects(List<PendingCascade> disconnects, List<Delivery> immediateAcks) {
        if (disconnects.isEmpty()) {
            return List.of();
        }
        Set<String> gateways;
        try {
            Set<String> keys = disconnects.stream().map(d -> d.disconnect().gatewayKey())
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            gateways = backoff.run("gateway registry", () -> cascade.gateways(keys));
        } catch (ProcessingAbortedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Gateway key lookup failed, {} disconnect event(s) acknowledged without cascading",
                    disconnects.size(), e);
            gateways = Set.of();
        }
        List<PendingCascade> cascades = new ArrayList<>();
        for (PendingCascade item : disconnects) {
            if (gateways.contains(item.disconnect().gatewayKey())) {
                cascades.add(item);
            } else {
                immediateAcks.add(item.delivery());
            }
        }
        return cascades;
    }

    /**
     * 网关掉线级联（V0.4-D spec 7）：本批网关的断开事件（已由 {@link #splitGatewayDisconnects} 筛出）交给
     * {@link GatewayPresenceCascade#cascade}，为每台子设备写一条来源为该网关的下线到子设备所在的流。在属性写库并确认之后、
     * 指令消息之前调用。
     *
     * <p>为什么不原地退避：子设备在 PostgreSQL 里查，若批内对数据库退避，PostgreSQL 故障期间任何一个直连设备断开都会让本 worker
     * 的遥测入库停摆（与指令消息同一原则）。因此查询的可恢复错误让这些断开事件全部保持未确认、不进死信，写出失败的网关的断开事件
     * 同样不确认；空闲后由认领重投、再次级联——重复的下线是空操作。级联不看断开是否生效：即使期间网关已重连，
     * 重投的断开照样级联，重新 login 的子设备 since 更晚、拒绝它，没有重新 login 的随之离线。
     * 超过最大投递次数进 MAX_DELIVERY_EXCEEDED（级联丢失，子设备停在「经网关在线」直到网关重新 login / logout 或数据事件）。
     * 意外错误记 ERROR 后照常确认（在线状态已写入，重投也不会好转）。
     */
    private void processCascades(List<PendingCascade> pending) {
        if (pending.isEmpty()) {
            return;
        }
        Set<String> failed;
        try {
            failed = cascade.cascade(pending.stream().map(PendingCascade::disconnect).toList());
            if (failed.isEmpty() && cascadeFailing.compareAndSet(true, false)) {
                log.info("Gateway offline cascade recovered");
            }
        } catch (ProcessingAbortedException e) {
            throw e;
        } catch (RuntimeException e) {
            if (!Backoff.isRecoverable(e)) {
                log.error("Gateway offline cascade failed unexpectedly, {} disconnect event(s) acknowledged without "
                        + "cascading", pending.size(), e);
                ack(pending.stream().map(PendingCascade::delivery).toList());
                return;
            }
            if (cascadeFailing.compareAndSet(false, true)) {
                log.warn("Gateway offline cascade unavailable, {} disconnect event(s) left for redelivery: {}",
                        pending.size(), e.toString());
            } else {
                log.debug("Gateway offline cascade still unavailable for {} disconnect event(s): {}", pending.size(),
                        e.toString());
            }
            return;
        }
        List<Delivery> acks = new ArrayList<>();
        for (PendingCascade item : pending) {
            if (!failed.contains(item.disconnect().gatewayKey())) {
                acks.add(item.delivery());
            }
        }
        if (acks.size() < pending.size()) {
            cascadeFailing.set(true);
        }
        ack(acks);
    }

    private static boolean isPresence(RawMessage message) {
        return message.type() == MessageType.PRESENCE_CONNECTED || message.type() == MessageType.PRESENCE_DISCONNECTED;
    }

    private static DataSeen later(DataSeen earlier, DataSeen later) {
        return later.ts() >= earlier.ts() ? later : earlier;
    }

    /** 一条属性数据对设备在线状态的影响；HTTP、CoAP 上报另按产品设置算出离线时刻（V1.1-A）。 */
    private static DataSeen seen(RawMessage message, String deviceKey, Map<String, DeviceIdentity> known) {
        long at = message.receivedAt();
        String connectionless = UplinkVia.connectionless(message);
        if (connectionless == null) {
            return new DataSeen(at, via(message));
        }
        DeviceIdentity identity = known == null ? null : known.get(deviceKey);
        long offlineAfter = identity != null ? identity.httpOfflineMillis()
                : 60_000L * DeviceIdentity.DEFAULT_HTTP_OFFLINE_MINUTES;
        return new DataSeen(at, connectionless, at + offlineAfter);
    }

    /** 网关用 HTTP 代报时，网关没有连接，只能靠这次请求知道它还在。 */
    private static GatewaySeen gatewaySeen(RawMessage message, Map<String, DeviceIdentity> known) {
        String gatewayKey = GatewayBinding.gatewayKey(message);
        return gatewayKey == null || UplinkVia.connectionless(message) == null ? null
                : new GatewaySeen(gatewayKey, seen(message, gatewayKey, known));
    }

    /** 有连接的属性数据的在线来源：带 gateway 属性为 {@code gateway:{gwDk}}，否则 direct。 */
    private static String via(RawMessage message) {
        String gatewayKey = GatewayBinding.gatewayKey(message);
        return gatewayKey == null ? PresenceStore.VIA_DIRECT : PresenceStore.viaGateway(gatewayKey);
    }

    /**
     * 批量写 InfluxDB，再一次提交最新值、补写 FIELD_REJECTED 记录并 ACK。
     * InfluxDB 拒绝的数据点（字段类型冲突）对应的投递进 FIELD_TYPE_CONFLICT；
     * 单条收尾阶段的意外错误只让该条进 PROCESSING_ERROR。其余投递在写库成功后才一次性 ACK（至少一次投递）。
     */
    private void writeProperties(List<PendingProperty> items) {
        List<TelemetryPoint> points = items.stream().map(i -> i.prepared().point()).toList();
        long writeStart = System.nanoTime();
        WriteResult result = timed("influx", () -> backoff.run("influx write", () -> ingestor.write(points)));
        log.debug("Influx write: lines={} rejected={} elapsedMs={}", points.size(), result.rejected().size(),
                (System.nanoTime() - writeStart) / 1_000_000);
        Set<Integer> rejected = result.rejected().stream()
                .map(WriteResult.Rejected::index).collect(Collectors.toSet());

        // 阶段一：剔除字段类型冲突的；逐条校验最新值参数，不合格的只死信该条，不进批
        List<PendingProperty> candidates = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            PendingProperty item = items.get(i);
            if (rejected.contains(i)) {
                dead(item.delivery(), DeadReason.FIELD_TYPE_CONFLICT);
                continue;
            }
            try {
                LatestValueStore.validate(item.prepared().point().fields());
                candidates.add(item);
            } catch (RuntimeException e) {
                log.error("Unexpected failure finishing delivery {}", item.delivery().id(), e);
                dead(item.delivery(), DeadReason.PROCESSING_ERROR);
            }
        }

        // 阶段二：最新值一次 pipeline 提交；批量失败（不可恢复）时退回逐条，使失败只影响出错的那一条
        List<PendingProperty> updated = timed("latest", () -> updateLatest(candidates));

        List<Delivery> acks = new ArrayList<>();
        Map<String, PresenceStore.DataSeen> reportedAt = new LinkedHashMap<>();
        for (PendingProperty item : updated) {
            TelemetryPoint p = item.prepared().point();
            try {
                log.debug("Latest values updated: deviceKey={} fields={} ts={}", p.deviceKey(), p.fields().size(),
                        p.ts());
                if (!item.prepared().rejected().isEmpty()) {
                    Map<String, String> details = RejectedFields.details(item.prepared().rejected());
                    // 先留痕再 ACK：两步之间崩溃只会产生重复死信记录，不会丢失
                    backoff.run("dead record", () -> {
                        bus.recordDead(item.delivery(), DeadReason.FIELD_REJECTED.name(), details);
                        return null;
                    });
                }
                acks.add(item.delivery());
                long receivedAt = item.delivery().message().receivedAt();
                recordIngestLatency(receivedAt);
                // 同一设备本批出现多次：取 receivedAt 最大的一条的来源；相同时取批内靠后的（同一设备可能经直连与网关两种来源）
                reportedAt.merge(p.deviceKey(), item.seen(), PipelineProcessor::later);
                if (item.gateway() != null) {
                    reportedAt.merge(item.gateway().deviceKey(), item.gateway().seen(), PipelineProcessor::later);
                }
            } catch (ProcessingAbortedException e) {
                throw e;
            } catch (RuntimeException e) {
                log.error("Unexpected failure finishing delivery {}", item.delivery().id(), e);
                dead(item.delivery(), DeadReason.PROCESSING_ERROR);
            }
        }
        timed("ack", () -> {
            ack(acks);
            return null;
        });
        markOnline(reportedAt);
        if (uplinkStats != null) {
            uplinkStats.record(updated.stream().map(i -> i.prepared().point()).toList());
        }
        meters.counter("conduit.pipeline.processed", "type", "property").increment(acks.size());
    }

    /**
     * 记录一条消息的入库端到端延迟：当前时间减 transport 的接收时间 receivedAt。
     * <p>只在此处（实时消费、写库与最新值均已成功、即将 ACK）记录，因此：失败进死信的消息没有「入库延迟」，不计入；
     * 遥测重放走 {@link TelemetryIngestor} 而不经过本类，处理的是旧数据，now - receivedAt 会是数小时乃至数天，
     * 混入会彻底污染百分位，所以重放天然不记录，指标也就不需要 source 标签，默认聚合查询无需过滤。
     * <p>时钟来源：receivedAt 取自 <b>transport 进程</b>的时钟，而此处计时用 <b>server 进程</b>的时钟。
     * 目前编排中两者在同一台宿主机上、时钟一致；若将来分机部署，时钟漂移会直接体现为延迟偏差，
     * 甚至出现负值。负值按 0 记录（样本数仍等于成功条数），避免图上出现看不懂的负延迟；
     * 正向偏差无法识别，使用方需知道分机部署时该指标含时钟差。
     * 本方法只做内存操作，不访问 Redis 或数据库。
     */
    private void recordIngestLatency(long receivedAtMillis) {
        long elapsed = Math.max(0L, clock.getAsLong() - receivedAtMillis);
        ingestLatency.record(elapsed, TimeUnit.MILLISECONDS);
    }

    /**
     * 把一批已校验的属性消息的最新值一次提交（pipeline，可恢复错误原地退避重试）。
     * 若批量提交遇到不可恢复的错误（例如某个 key 类型被污染），退回逐条更新，只让出错的那条进 PROCESSING_ERROR；
     * 脚本按时间戳比较、幂等，批量已执行的部分在逐条重做时不会改变结果。
     *
     * @return 最新值已更新成功的条目（保持原顺序）
     */
    private List<PendingProperty> updateLatest(List<PendingProperty> candidates) {
        if (candidates.isEmpty()) {
            return candidates;
        }
        // 只对批量路径做合并：剔除被同批后续消息完全覆盖的点，每台设备通常只剩一次脚本调用
        // （等价性见 LatestCoalescer）。被剔除者的最新值贡献已被后续点覆盖，照常算作已更新、照常 ACK。
        // 批量失败时下面的逐条回退仍对全部候选逐个执行、不做合并，出错路径与改动前完全一致。
        List<TelemetryPoint> points = LatestCoalescer.coalesce(
                candidates.stream().map(i -> i.prepared().point()).toList());
        try {
            backoff.run("latest update batch", () -> {
                ingestor.updateLatestBatch(points);
                return null;
            });
            return candidates;
        } catch (ProcessingAbortedException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Batch latest update failed ({} items), falling back to per-item update: {}",
                    candidates.size(), e.toString());
        }
        List<PendingProperty> ok = new ArrayList<>();
        for (PendingProperty item : candidates) {
            TelemetryPoint p = item.prepared().point();
            try {
                backoff.run("latest update", () -> {
                    ingestor.updateLatest(p);
                    return null;
                });
                ok.add(item);
            } catch (ProcessingAbortedException e) {
                throw e;
            } catch (RuntimeException e) {
                log.error("Unexpected failure finishing delivery {}", item.delivery().id(), e);
                dead(item.delivery(), DeadReason.PROCESSING_ERROR);
            }
        }
        return ok;
    }

    /**
     * 把本批成功落库并已 ACK 的设备按「数据」来源标记为在线（{@link PresenceStore#applyDataBatch}，一次 pipeline 往返）：
     * 补偿「设备在 transport 订阅之前就已连接、没有收到连接事件」的情况。时间取该设备本批消息的最大 receivedAt
     * （transport 主机时钟，与 EMQX 事件时钟不同源），因此数据<b>不会推进</b>乱序保护用的 since：已在线不变，
     * 离线设备只有数据时间超过断连时间加宽限期才会复活，晚到的断连事件仍然生效。
     * 必须在 ACK 之后执行；这是尽力而为的附带动作，Redis 失败只在每批记一次 WARN，不重试、不影响 ACK。
     * 遥测重放不走这条路径：重放的是旧数据，会把已离线设备误标为在线（spec 4.3）。
     */
    private void markOnline(Map<String, PresenceStore.DataSeen> reportedAt) {
        if (reportedAt.isEmpty()) {
            return;
        }
        try {
            presence.applyDataBatch(reportedAt);
        } catch (RuntimeException e) {
            log.warn("Failed to mark {} device(s) online from data (best effort, ignored): {}", reportedAt.size(),
                    e.getMessage());
        }
    }

    /** 批量 ACK（空列表直接返回；总线按各投递所在的流分组确认），暂时性故障原地重试。 */
    private void ack(List<Delivery> deliveries) {
        if (deliveries.isEmpty()) {
            return;
        }
        backoff.run("ack", () -> {
            bus.ack(props.group(), deliveries);
            return null;
        });
        log.debug("Acked {} deliveries", deliveries.size());
    }

    /**
     * 无详情的死信。DEBUG 记一行；PROCESSING_ERROR 的调用方已记 ERROR（含堆栈），这里不再重复。
     * 带详情的重载由调用方（DecodeException 分支）已记 DEBUG。
     */
    private void dead(Delivery delivery, DeadReason reason) {
        if (reason != DeadReason.PROCESSING_ERROR) {
            log.debug("Dead-lettering {}: {}", delivery.id(), reason);
        }
        dead(delivery, reason, Map.of());
    }

    /** 写死信记录、ACK 原投递并计数 conduit.pipeline.dead；details 写入死信记录。 */
    private void dead(Delivery delivery, DeadReason reason, Map<String, String> details) {
        // 先留痕再 ACK，分两步各自重试：ACK 暂时失败时不会重复写死信记录
        backoff.run("dead letter", () -> {
            bus.recordDead(delivery, reason.name(), details);
            return null;
        });
        ack(List.of(delivery));
        meters.counter("conduit.pipeline.dead", "reason", reason.name()).increment();
    }
}
