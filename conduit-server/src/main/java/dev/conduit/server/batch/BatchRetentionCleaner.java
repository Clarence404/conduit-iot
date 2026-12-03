package dev.conduit.server.batch;

import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.BatchJobClaimMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * 批量任务保留期清理（V0.4-A3 spec 9）：删除 finished_at 早于「现在 − conduit.batch.retention」（默认 90 天）的终态任务，
 * 设备执行记录随外键级联删除。由 {@link BatchJobRunner} 每天调用一次（进程启动后首轮即执行）；多个实例同时清理也安全（单条 DELETE）。
 * 跨租户，经 {@code callAsSystemQuietly} 进入系统模式（周期性维护任务），确有删除时记一行 INFO。
 */
@Component
public class BatchRetentionCleaner {

    private static final Logger log = LoggerFactory.getLogger(BatchRetentionCleaner.class);

    private final BatchJobClaimMapper mapper;
    private final BatchProperties props;

    public BatchRetentionCleaner(BatchJobClaimMapper mapper, BatchProperties props) {
        this.mapper = mapper;
        this.props = props;
    }

    /**
     * 清理一次。
     *
     * @param now 当前时刻
     * @return 删除的任务数
     */
    public int purge(Instant now) {
        OffsetDateTime cutoff = OffsetDateTime.ofInstant(now.minus(props.retention()), ZoneOffset.UTC);
        int n = TenantContext.callAsSystemQuietly("batch-retention", () -> mapper.purgeFinishedBefore(cutoff));
        if (n > 0) {
            log.info("Batch jobs purged: count={} finishedBefore={}", n, cutoff);
        }
        return n;
    }
}
