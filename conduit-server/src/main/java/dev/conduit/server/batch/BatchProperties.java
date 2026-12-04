package dev.conduit.server.batch;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 批量任务配置（前缀 conduit.batch，V0.4-A3 spec 5、6.2）。任一项非法（非正数、心跳不小于租约）时启动失败。
 *
 * @param maxTargets         单个任务的目标设备上限，超出创建返回 400 TOO_MANY_TARGETS
 * @param maxActivePerTenant 每租户 RUNNING + PAUSED 任务上限，达到后创建返回 409 TOO_MANY_ACTIVE_JOBS
 * @param executor           执行器开关（{@code conduit.batch.executor.enabled}）；关闭时本实例不认领、不执行任何任务，
 *                           接口照常可用。测试配置默认关闭，执行器自己的集成测试显式打开
 * @param poll               每个实例尝试认领任务的间隔
 * @param claimPerRound      每次认领最多认领的任务数
 * @param maxJobsPerInstance 本实例同时持有的活跃任务（RUNNING / PAUSED）上限
 * @param maxTrackingJobsPerInstance 本实例同时持有的只需跟踪的终态任务上限（不占活跃名额，每个 poll 间隔推进一轮）
 * @param lease              认领与每次续期的租约时长；执行者宕机后最多这么久由其他实例接手
 * @param heartbeat          续期间隔，必须小于 lease
 * @param tick               每个持有的任务执行一轮的间隔
 * @param resultBatch        每轮最多推进结果的设备数（也是每轮最多开始的设备数上限）
 * @param retryOffline       需在线检查类型（INVOKE_SERVICE、ROTATE_SECRET）的设备不在线、或 INVOKE_SERVICE 未结束指令已满时，多久后再试
 * @param staleClaim         「RUNNING 无 ref_id」超过多久视为执行者在调用前后宕机，按 spec 5.3 补回或重做；必须长于 lease
 * @param maxRatePerTenant   本机同租户全部任务合计的每秒台数上限（只按本机分配，不跨实例精确限速，spec 5.4）
 * @param trackingGrace      结果跟踪期 = 截止时间 + 该时长（spec 4.1）
 * @param retention          终态任务（及其设备记录）的保留期，按 finished_at 每天清理一次
 */
@ConfigurationProperties("conduit.batch")
public record BatchProperties(@DefaultValue("10000") int maxTargets,
                              @DefaultValue("10") int maxActivePerTenant,
                              @DefaultValue Executor executor,
                              @DefaultValue("2s") Duration poll,
                              @DefaultValue("4") int claimPerRound,
                              @DefaultValue("50") int maxJobsPerInstance,
                              @DefaultValue("500") int maxTrackingJobsPerInstance,
                              @DefaultValue("30s") Duration lease,
                              @DefaultValue("10s") Duration heartbeat,
                              @DefaultValue("1s") Duration tick,
                              @DefaultValue("500") int resultBatch,
                              @DefaultValue("30s") Duration retryOffline,
                              @DefaultValue("60s") Duration staleClaim,
                              @DefaultValue("50") int maxRatePerTenant,
                              @DefaultValue("10m") Duration trackingGrace,
                              @DefaultValue("90d") Duration retention) {

    /**
     * 执行器开关。
     *
     * @param enabled 为 false 时本实例的执行器不启动
     */
    public record Executor(@DefaultValue("true") boolean enabled) {
    }

    /** 校验全部数值为正、心跳短于租约、stale-claim 长于租约，否则启动失败。 */
    public BatchProperties {
        if (maxTargets <= 0 || maxActivePerTenant <= 0) {
            throw new IllegalArgumentException("conduit.batch.max-targets / max-active-per-tenant must be positive");
        }
        if (executor == null) {
            executor = new Executor(true);
        }
        if (claimPerRound <= 0 || maxJobsPerInstance <= 0 || maxTrackingJobsPerInstance <= 0 || resultBatch <= 0
                || maxRatePerTenant <= 0) {
            throw new IllegalArgumentException("conduit.batch.claim-per-round / max-jobs-per-instance / "
                    + "max-tracking-jobs-per-instance / result-batch / max-rate-per-tenant must be positive");
        }
        for (Duration d : new Duration[]{poll, lease, heartbeat, tick, retryOffline, staleClaim, trackingGrace, retention}) {
            if (d == null || d.isNegative() || d.isZero()) {
                throw new IllegalArgumentException("conduit.batch durations must be positive");
            }
        }
        if (heartbeat.compareTo(lease) >= 0) {
            throw new IllegalArgumentException("conduit.batch.heartbeat must be shorter than conduit.batch.lease");
        }
        // 补回只看「无 ref_id 的时长」：必须长于租约，正常持有者的在途调用才不会被当作宕机遗留（正确性另由租约栅栏保证）
        if (staleClaim.compareTo(lease) <= 0) {
            throw new IllegalArgumentException("conduit.batch.stale-claim must be longer than conduit.batch.lease");
        }
    }

    /** 全部取默认值（单元测试用）。 */
    public static BatchProperties defaults() {
        return new BatchProperties(10000, 10, new Executor(true), Duration.ofSeconds(2), 4, 50, 500,
                Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(1), 500, Duration.ofSeconds(30),
                Duration.ofSeconds(60), 50, Duration.ofMinutes(10), Duration.ofDays(90));
    }
}
