package dev.conduit.server.batch;

import lombok.Getter;

/**
 * 任务计数的增量（执行器在一个事务中累计设备记录的状态改写，最后一次性调整 batch_job 的计数）。
 * 每次 {@link #move} 记一台设备从一个状态到另一个状态，增量之和恒为 0，所以「各状态计数之和 = total」始终成立。
 * <p>用带 getter 的可变类而不是 record：MyBatis 以 getter 读取 {@code #{d.pending}} 等参数。
 */
@Getter
public final class BatchCounts {
    private int pending;
    private int running;
    private int succeeded;
    private int failed;
    private int skipped;
    private int unknown;

    /** 记 n 台设备从 from 改为 to；n ≤ 0 或 from == to 时不变。 */
    public BatchCounts move(BatchItemState from, BatchItemState to, int n) {
        if (n <= 0 || from == to) {
            return this;
        }
        add(from, -n);
        add(to, n);
        return this;
    }

    /** 记一台设备从 from 改为 to。 */
    public BatchCounts move(BatchItemState from, BatchItemState to) {
        return move(from, to, 1);
    }

    /** 是否没有任何增量。 */
    public boolean isEmpty() {
        return pending == 0 && running == 0 && succeeded == 0 && failed == 0 && skipped == 0 && unknown == 0;
    }

    /** 某状态的增量。 */
    public int of(BatchItemState state) {
        return switch (state) {
            case PENDING -> pending;
            case RUNNING -> running;
            case SUCCEEDED -> succeeded;
            case FAILED -> failed;
            case SKIPPED -> skipped;
            case UNKNOWN -> unknown;
        };
    }

    private void add(BatchItemState state, int n) {
        switch (state) {
            case PENDING -> pending += n;
            case RUNNING -> running += n;
            case SUCCEEDED -> succeeded += n;
            case FAILED -> failed += n;
            case SKIPPED -> skipped += n;
            case UNKNOWN -> unknown += n;
        }
    }

    @Override
    public String toString() {
        return "BatchCounts{pending=" + pending + ", running=" + running + ", succeeded=" + succeeded + ", failed="
                + failed + ", skipped=" + skipped + ", unknown=" + unknown + "}";
    }
}
