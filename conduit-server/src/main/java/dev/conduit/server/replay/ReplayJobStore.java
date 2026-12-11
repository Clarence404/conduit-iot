package dev.conduit.server.replay;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

/**
 * 重放任务的持久化与租约（分布式部署 spec 6.5）：提交、查询、取消由任意 server 实例经此访问同一张表；
 * 执行者以带条件的单条 UPDATE 认领、续期、写进度与收尾，条件中都带 lease_owner，失去租约后写入一律不生效；
 * 插入与认领成功后再读一次整行（见 {@link ReplayJobMapper} 为何不用 RETURNING）。
 * 时间由调用方传入（各实例的注入时钟，三台时钟同步是部署前提），统一按 UTC 写入 timestamptz。
 * 表不带 tenant_id，调用无需绑定租户。
 */
@Component
public class ReplayJobStore {

    private final ReplayJobMapper mapper;

    public ReplayJobStore(ReplayJobMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 插入一条 RUNNING 任务。
     *
     * @return 新任务；已有 RUNNING 任务（部分唯一索引冲突）时为 empty
     */
    public Optional<ReplayJob> insertRunning(long from, long to, String createdBy, Instant now) {
        ReplayJob job = new ReplayJob();
        job.setFromMs(from);
        job.setToMs(to);
        job.setCreatedBy(createdBy);
        job.setStartedAt(odt(now));
        if (mapper.insertRunning(job) == 0 || job.getId() == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(mapper.selectById(job.getId()));
    }

    /** 最近一次提交的任务；从未提交过为 empty。 */
    public Optional<ReplayJob> latest() {
        return Optional.ofNullable(mapper.latest());
    }

    /**
     * 请求取消：只给 RUNNING 任务置标志，状态保持 RUNNING，由执行者在批间读到后改为 CANCELLED。
     *
     * @return 是否有 RUNNING 任务被置上标志
     */
    public boolean requestCancel() {
        return mapper.requestCancel() > 0;
    }

    /**
     * 认领 RUNNING 且租约为空或已过期的任务，租约到期时间为 now + lease。
     *
     * @return 认领到的任务（含断点与已累计的计数）；没有可认领的任务时为 empty
     */
    public Optional<ReplayJob> claim(String owner, Instant now, Duration lease) {
        if (mapper.claim(owner, odt(now), odt(now.plus(lease))) == 0) {
            return Optional.empty();
        }
        return Optional.ofNullable(mapper.selectRunningOwnedBy(owner));
    }

    /** 持有者续期到 now + lease；返回 false 表示已不是持有者或任务已结束。 */
    public boolean renew(long id, String owner, Instant now, Duration lease) {
        return mapper.renew(id, owner, odt(now.plus(lease))) > 0;
    }

    /**
     * 持有者写回断点并累加本批的计数增量。
     *
     * @param cursors 每条流已处理到的条目 id（流键 → id，含之前已完成的流），续跑时各流从其后开始
     * @return false 表示已失去租约或任务已结束，本次计数不生效，调用方应立即停止
     */
    public boolean saveProgress(long id, String owner, Map<String, String> cursors,
                                long dScanned, long dWritten, long dSkipped, long dRejected) {
        return mapper.saveProgress(id, owner, ReplayJob.toJson(cursors), dScanned, dWritten, dSkipped, dRejected) > 0;
    }

    /**
     * 持有者把任务置为终态。
     *
     * @param error FAILED 时的原因，其余状态传 null
     * @return false 表示已失去租约或任务已结束
     */
    public boolean finish(long id, String owner, ReplayState state, String error, Instant now) {
        return mapper.finish(id, owner, state.name(), error, odt(now)) > 0;
    }

    /** 任务是否已请求取消；记录已不存在时也返回 true，让执行者停止。 */
    public boolean isCancelRequested(long id) {
        Boolean requested = mapper.isCancelRequested(id);
        return requested == null || requested;
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
