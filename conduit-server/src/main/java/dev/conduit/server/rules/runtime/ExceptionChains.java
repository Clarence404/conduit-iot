package dev.conduit.server.rules.runtime;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * 沿异常 cause 链查找指定类型（同 {@code pipeline.Backoff#isRecoverable} 的约定）。处理器代码可能捕获运行时异常
 * 再包装抛出，只看顶层类型会把被包装的副作用失败、栅栏失败误判为处理器缺陷而跳过消息。按引用去重，防止 cause 成环。
 */
final class ExceptionChains {

    private ExceptionChains() {
    }

    /**
     * 返回链上第一个属于任一给定类型的异常（含 {@code t} 本身），没有返回 null。
     *
     * @param t     起点，可为 null
     * @param types 要找的类型
     */
    @SafeVarargs
    static Throwable find(Throwable t, Class<? extends Throwable>... types) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cur = t; cur != null && seen.add(cur); cur = cur.getCause()) {
            for (Class<? extends Throwable> type : types) {
                if (type.isInstance(cur)) {
                    return cur;
                }
            }
        }
        return null;
    }
}
