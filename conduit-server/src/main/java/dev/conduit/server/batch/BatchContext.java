package dev.conduit.server.batch;

import dev.conduit.server.auth.AuthPrincipal;

import java.util.Objects;

/**
 * 批量任务调用 A1 指令 / A2 影子时携带的上下文（V0.4-A3 spec 7）：所属任务 id 与执行身份。
 * <p>只用于标记记录来源与操作人快照；租户与 {@code AuthorizationContext} 由调用方（执行器）事先设置，
 * 接受本上下文的方法不会据此解析身份或切换租户。
 *
 * @param batchJobId 批量任务 id，写入 {@code device_command.batch_job_id} 与期望值条目的 {@code batchJobId}
 * @param actor      执行身份（创建人或最后一次「继续」的人）；userId 记为指令创建人，用户名用于操作人标签
 * @param leaseOwner 调用方持有的任务租约 owner（执行器传入）。非空时 A1 / A2 在建指令 / 写期望值的同一事务里
 *                   先经 {@link BatchLeaseFence} 校验租约仍有效，失效则回滚并抛 {@link BatchLeaseLostException}；
 *                   为空表示不做租约栅栏（只用于测试与不经执行器的调用）
 */
public record BatchContext(long batchJobId, AuthPrincipal actor, String leaseOwner) {

    /** 操作人标签列（{@code device_command.created_by_name}）的最大字符数。 */
    public static final int MAX_LABEL_LENGTH = 64;

    public BatchContext {
        Objects.requireNonNull(actor, "actor");
    }

    /** 不带租约栅栏的上下文（Task 1 的调用方式）。 */
    public BatchContext(long batchJobId, AuthPrincipal actor) {
        this(batchJobId, actor, null);
    }

    /**
     * 操作人标签「用户名（批量 #id）」。总长超过 64 字符时截短用户名部分，后缀始终完整保留，
     * 以便从标签看出来自哪个任务。
     */
    public String operatorLabel() {
        String suffix = "（批量 #" + batchJobId + "）";
        String name = actor.username() == null ? "" : actor.username();
        int room = MAX_LABEL_LENGTH - suffix.length();
        if (name.length() > room) {
            int cut = Math.max(room, 0);
            // 不把代理对拆成半个字符
            if (cut > 0 && Character.isHighSurrogate(name.charAt(cut - 1))) {
                cut--;
            }
            name = name.substring(0, cut);
        }
        return name + suffix;
    }
}
