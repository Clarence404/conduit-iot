package dev.conduit.server.batch;

/**
 * 执行器写入时发现已失去任务租约（被他人接手、租约过期后被接口取消收尾，或任务已随产品删除）。
 * 抛出即回滚当前事务；执行器随即停止该任务、不收尾，由下一个认领者继续（spec 5.1）。
 */
public class BatchLeaseLostException extends RuntimeException {

    private final long jobId;

    public BatchLeaseLostException(long jobId) {
        super("Batch job lease lost: " + jobId);
        this.jobId = jobId;
    }

    /** 失去租约的任务 id。 */
    public long jobId() {
        return jobId;
    }
}
