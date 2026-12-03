package dev.conduit.server.batch;

import dev.conduit.server.batch.BatchJobDtos.ThresholdSample;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 任务视图的阈值样本与执行器判断同一口径：累计数减去上次继续时的基线，不小于 0，跳过不计。
 */
class BatchThresholdSampleTest {

    @Test
    void subtractsBaselineAndIgnoresSkipped() {
        BatchJob job = new BatchJob();
        job.setSucceededCount(30);
        job.setFailedCount(12);
        job.setUnknownCount(4);
        job.setSkippedCount(50);
        job.setThresholdBaseSucceeded(20);
        job.setThresholdBaseFailed(10);
        job.setThresholdBaseUnknown(3);
        assertThat(BatchJobService.thresholdSample(job)).isEqualTo(new ThresholdSample(13, 2));
    }

    @Test
    void treatsMissingBaselineAsZeroAndClampsNegatives() {
        BatchJob job = new BatchJob();
        job.setSucceededCount(5);
        job.setFailedCount(1);
        job.setUnknownCount(0);
        assertThat(BatchJobService.thresholdSample(job)).isEqualTo(new ThresholdSample(6, 1));
        job.setThresholdBaseSucceeded(9);
        assertThat(BatchJobService.thresholdSample(job)).isEqualTo(new ThresholdSample(1, 1));
    }
}
