package dev.conduit.server.replay;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.bus.Delivery;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.pipeline.Backoff;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;
import dev.conduit.server.pipeline.IngestSource;
import dev.conduit.server.pipeline.TelemetryIngestor;
import dev.conduit.server.telemetry.TelemetryPoint;
import dev.conduit.server.telemetry.WriteResult;
import dev.conduit.server.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 遥测重放（V0.2-R3 spec 4；分布式部署 spec 6.5）：把总线上行流中保留的原始报文按时间范围重新写入时序库，用于 InfluxDB 断电丢数后的恢复。
 * 任务存 PostgreSQL（{@link ReplayJobStore}），任意 server 实例都能提交、查询、取消；同一时刻只允许一个 RUNNING 任务，
 * 由某个实例的 {@link ReplayRunner} 以租约认领并分批执行，本类提供提交 / 查询 / 取消与供执行者调用的批处理方法。
 * 与正常流水线共用 {@link TelemetryIngestor}，但<b>不更新在线状态、不写死信、不 ACK</b>——重放的是旧数据，
 * 会把已离线设备标成在线，死信也会被重复写入污染首页统计。写入幂等（同时间戳覆盖、最新值按 ts 比较），
 * 所以重放可以与正常消费并行，重复重放（含执行者宕机后从断点重做一段）也无害。
 */
@Service
public class ReplayService {

    /** 每批从流中读取的条目数（spec 4.3）。 */
    static final int BATCH_SIZE = 500;

    /**
     * 可恢复错误（读流、写库）的最大尝试次数：配合 1s→30s 退避（1+2+4+8+16+30+30），约 90 秒后仍不可用就把任务置为 FAILED。
     * 取 8 是为了足够撑过一次 InfluxDB 重启，又不至于让取消被重试阶梯卡住太久；
     * 取消只在批次之间检查，所以不能设为不限次数，否则面对宕机的 InfluxDB 任务将无法取消。
     * 退避期间租约由执行者的独立心跳续期。重放是人工发起的恢复动作，失败后重新提交即可，因此不做成配置项。
     */
    static final int MAX_ATTEMPTS = 8;

    /** Redis 流条目序号是无符号 64 位整数，取最大值作为「某毫秒内的最后一条」。 */
    private static final String MAX_SEQUENCE = "18446744073709551615";

    private static final Logger log = LoggerFactory.getLogger(ReplayService.class);

    /**
     * 一批的处理结果（scanned 即批大小，由调用方计）。
     *
     * @param written  成功写入时序库的测点消息数
     * @param skipped  信封损坏、非属性消息、解码失败与被 InfluxDB 拒绝的条数
     * @param rejected 物模型校验剔除了全部测点的条数
     */
    record BatchCounts(long written, long skipped, long rejected) {
    }

    private final ReplayJobStore store;
    private final MessageBus bus;
    private final TelemetryIngestor ingestor;
    private final Clock clock;
    private final Backoff backoff;

    @Autowired
    public ReplayService(ReplayJobStore store, MessageBus bus, TelemetryIngestor ingestor, Clock clock) {
        this(store, bus, ingestor, clock, new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(30), MAX_ATTEMPTS));
    }

    /** 可替换退避的构造器，测试用（缩短重试间隔）。 */
    ReplayService(ReplayJobStore store, MessageBus bus, TelemetryIngestor ingestor, Clock clock, Backoff backoff) {
        this.store = store;
        this.bus = bus;
        this.ingestor = ingestor;
        this.clock = clock;
        this.backoff = backoff;
    }

    /**
     * 提交一次重放：插入一条 RUNNING 任务并返回提交时的快照，实际执行由某个实例的执行者认领后进行。
     *
     * @param createdBy 提交者用户名，仅用于记录
     * @throws ApiException 400 参数非法（见 {@link ReplayRequest#validated()}）；409 已有任务正在运行（任意实例提交的）
     */
    public ReplayStatus start(ReplayRequest request, String createdBy) {
        ReplayRequest valid = request.validated();
        ReplayJob job = store.insertRunning(valid.from(), valid.to(), createdBy, clock.instant())
                .orElseThrow(() -> ApiException.conflict("REPLAY_ALREADY_RUNNING"));
        log.info("Telemetry replay submitted: id={} from={} to={} by={}", job.getId(), valid.from(), valid.to(), createdBy);
        return job.toStatus();
    }

    /** 当前（或最近一次）任务的状态；从未提交过返回 {@link ReplayStatus#none()}。 */
    public ReplayStatus status() {
        return store.latest().map(ReplayJob::toStatus).orElseGet(ReplayStatus::none);
    }

    /**
     * 请求取消正在运行的任务：只置标志，状态保持 RUNNING，执行者在下一个批次之间看到后改为 CANCELLED；
     * 没有存活的执行者时，下一个认领者读到标志直接结束为 CANCELLED。
     * 取消不是即时的：若执行者正处于可恢复错误的重试阶梯（最长约 90 秒），要等它结束才会停止，界面不应承诺立即取消。
     *
     * @throws ApiException 409 没有正在运行的任务
     */
    public ReplayStatus cancel() {
        if (!store.requestCancel()) {
            throw ApiException.conflict("REPLAY_NOT_RUNNING");
        }
        log.info("Telemetry replay cancellation requested");
        return status();
    }

    /** 区间左端：左闭的毫秒映射为该毫秒的第一条 id。 */
    static String startId(long from) {
        return from + "-0";
    }

    /** 区间右端：右开的毫秒映射为前一毫秒的最后一条 id（两端都含的 XRANGE 区间）。 */
    static String endId(long to) {
        return (to - 1) + "-" + MAX_SEQUENCE;
    }

    /**
     * 从 startId（含）起读取一批，最多 {@link #BATCH_SIZE} 条；可恢复错误原地退避重试，超限后抛出最后一次异常。
     *
     * 每条流各自推进游标，由执行者逐流调用。
     *
     * @param streamKey 要读的流键
     * @return 本批条目，空表示该流已读完整个区间
     */
    List<Delivery> readBatch(String streamKey, String startId, String endId) {
        return backoff.run("replay range", () -> bus.range(streamKey, startId, endId, BATCH_SIZE));
    }

    /**
     * 本次重放要遍历的流：总线当前可读的全部流（当前 epoch 与未删除的上一 epoch），再加旧单流
     * {@link BusLayout#LEGACY_KEY}（升级前写入、窗口可能覆盖；流已不存在时读到空区间，等价于「仍存在才读」），去重保序。
     */
    List<String> replayStreamKeys() {
        Set<String> keys = new LinkedHashSet<>();
        List<String> readable = bus.readableKeys();
        if (readable != null) {
            keys.addAll(readable);
        }
        keys.add(BusLayout.LEGACY_KEY);
        return List.copyOf(keys);
    }

    /**
     * 重放一批条目：逐条解码校验攒成数据点，整批写时序库，再逐条写最新值。
     * 信封损坏、非属性消息与解码失败计入 skipped；全部测点被剔除计入 rejected（不写死信）；
     * 被 InfluxDB 拒绝的数据点（字段类型冲突）计入 skipped；其余计入 written。
     * 部分测点被剔除的消息照常写入已通过的测点，计为 written。
     * 可恢复错误原地退避重试，超限或不可恢复时异常抛给执行者，本批计数不写回（续跑时整批重做，写入幂等）。
     *
     * @return 本批的写入 / 跳过 / 剔除计数
     */
    BatchCounts replayBatch(List<Delivery> batch) {
        long written = 0;
        long skipped = 0;
        long rejectedCount = 0;
        List<TelemetryPoint> points = new ArrayList<>();
        for (Delivery delivery : batch) {
            RawMessage message;
            try {
                message = delivery.message();
            } catch (IllegalArgumentException e) {
                skipped++;
                continue;
            }
            if (message.type() != MessageType.PROPERTY) {
                skipped++;
                continue;
            }
            try {
                points.add(backoff.run("replay prepare", () -> ingestor.prepare(delivery.id(), message, IngestSource.REPLAY)).point());
            } catch (DecodeException e) {
                if (e.reason() == DeadReason.FIELD_REJECTED) {
                    rejectedCount++;
                } else {
                    skipped++;
                }
            }
        }
        if (points.isEmpty()) {
            return new BatchCounts(written, skipped, rejectedCount);
        }
        WriteResult result = backoff.run("replay influx write", () -> ingestor.write(points));
        Set<Integer> rejected = result.rejected().stream()
                .map(WriteResult.Rejected::index).collect(Collectors.toSet());
        for (int i = 0; i < points.size(); i++) {
            if (rejected.contains(i)) {
                skipped++;
                continue;
            }
            TelemetryPoint point = points.get(i);
            backoff.run("replay latest update", () -> {
                ingestor.updateLatest(point);
                return null;
            });
            written++;
        }
        return new BatchCounts(written, skipped, rejectedCount);
    }

    /**
     * 下一批的起始 id：同一毫秒内序号加一。序号是无符号 64 位，用无符号解析与格式化。
     *
     * @param lastId 本批最后一条的 id，形如 {@code 1760400000000-7}
     */
    static String nextId(String lastId) {
        int dash = lastId.indexOf('-');
        String millis = lastId.substring(0, dash);
        long sequence = Long.parseUnsignedLong(lastId.substring(dash + 1));
        if (sequence == -1L) {
            // 序号已是无符号最大值，加一会回绕为 0 而重复读取同一批；改为推进到下一毫秒。
            return (Long.parseLong(millis) + 1) + "-0";
        }
        return millis + "-" + Long.toUnsignedString(sequence + 1);
    }
}
