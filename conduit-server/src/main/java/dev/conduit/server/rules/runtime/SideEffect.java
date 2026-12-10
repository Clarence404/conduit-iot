package dev.conduit.server.rules.runtime;

/**
 * 处理器产生的副作用动作。在带租约栅栏的事务中执行，
 * 实现须以 effectKey 的唯一约束保证幂等（重放撞约束视为已做过）。
 */
@FunctionalInterface
public interface SideEffect {

    /** 执行副作用。 */
    void apply();
}
