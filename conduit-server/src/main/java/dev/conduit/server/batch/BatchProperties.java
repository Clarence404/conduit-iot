package dev.conduit.server.batch;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 批量任务配置（前缀 conduit.batch，V0.4-A3 spec 6.2、5）。
 * <p>本类先放创建校验用到的两项；执行器参数（认领间隔、租约、心跳、每轮认领数、实例持有上限、租户限速等）
 * 由执行器任务追加为新的组件，均带默认值，不影响已有配置。
 *
 * @param maxTargets         单个任务的目标设备上限，超出创建返回 400 TOO_MANY_TARGETS
 * @param maxActivePerTenant 每租户 RUNNING + PAUSED 任务上限，达到后创建返回 409 TOO_MANY_ACTIVE_JOBS
 */
@ConfigurationProperties("conduit.batch")
public record BatchProperties(@DefaultValue("10000") int maxTargets,
                              @DefaultValue("10") int maxActivePerTenant) {

    /** 两项都必须为正数，否则启动失败。 */
    public BatchProperties {
        if (maxTargets <= 0 || maxActivePerTenant <= 0) {
            throw new IllegalArgumentException("conduit.batch.max-targets / max-active-per-tenant must be positive");
        }
    }

    /** 全部取默认值（单元测试用）。 */
    public static BatchProperties defaults() {
        return new BatchProperties(10000, 10);
    }
}
