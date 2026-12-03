package dev.conduit.server.batch;

import dev.conduit.server.batch.BatchJobDtos.ThresholdSample;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 阈值样本 {@link ThresholdSample#of}（执行器判断与任务视图共用）：样本 = 成功 + 失败 + 未知的总量相对上次继续时基线的增量，
 * 失败 = 失败数增量且不超过样本，跳过不计；UNKNOWN 在继续之后被改写为 SUCCEEDED / FAILED 不算新样本（终审 I1）。
 */
class BatchThresholdSampleTest {

    private static BatchJob job(int succeeded, int failed, int unknown, int skipped) {
        BatchJob job = new BatchJob();
        job.setSucceededCount(succeeded);
        job.setFailedCount(failed);
        job.setUnknownCount(unknown);
        job.setSkippedCount(skipped);
        return job;
    }

    private static void baseline(BatchJob job, int succeeded, int failed, int unknown) {
        job.setThresholdBaseSucceeded(succeeded);
        job.setThresholdBaseFailed(failed);
        job.setThresholdBaseUnknown(unknown);
    }

    @Test
    void subtractsBaselineAndIgnoresSkipped() {
        BatchJob job = job(30, 12, 4, 50);
        baseline(job, 20, 10, 3);
        assertThat(ThresholdSample.of(job)).isEqualTo(new ThresholdSample(13, 2));
    }

    @Test
    void treatsMissingBaselineAsZero() {
        assertThat(ThresholdSample.of(job(5, 1, 0, 0))).isEqualTo(new ThresholdSample(6, 1));
    }

    @Test
    void totalBelowBaselineGivesEmptySample() {
        // 总量低于基线（例如改写把 UNKNOWN 推回在途）：样本 0、失败 0，不出现负数
        BatchJob job = job(5, 1, 0, 0);
        baseline(job, 9, 0, 0);
        assertThat(ThresholdSample.of(job)).isEqualTo(new ThresholdSample(0, 0));
    }

    @Test
    void rewriteAfterResumeIsNotANewSample() {
        // 继续时成功 20、未知 10；之后只有 10 台 UNKNOWN 被迟到回执改写为 FAILED，没有新设备结束
        BatchJob job = job(20, 10, 0, 0);
        baseline(job, 20, 0, 10);
        assertThat(ThresholdSample.of(job)).isEqualTo(new ThresholdSample(0, 0));
        // 改写为 SUCCEEDED 同样不增加样本，不会稀释失败率
        BatchJob ok = job(30, 0, 0, 0);
        baseline(ok, 20, 0, 10);
        assertThat(ThresholdSample.of(ok)).isEqualTo(new ThresholdSample(0, 0));
    }

    @Test
    void rewrittenFailuresCountOnceNewDevicesFinish() {
        // 继续后 10 台 UNKNOWN 改写为 FAILED，又新结束 4 台（成功 3、失败 1）：样本 4，失败增量 11 截到 4
        BatchJob job = job(23, 11, 0, 0);
        baseline(job, 20, 0, 10);
        // （旧口径逐项夹紧会得到样本 14、失败 11）；失败率不超过 100 %
        assertThat(ThresholdSample.of(job)).isEqualTo(new ThresholdSample(4, 4));
    }
}
