package dev.conduit.server.rules.runtime;

import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;

/**
 * 副作用事务失败（数据库不可用、提交失败、动作本身出错等，栅栏失败与重复键除外）：副作用没有生效。
 * 处理线程收到后不得把该条消息当作已处理，而是丢弃内存状态、退避后从存档重放，保证副作用不丢。
 */
public class SideEffectFailedException extends RuntimeException {

    public SideEffectFailedException(StreamRef ref, String effectKey, Throwable cause) {
        super("Side effect " + effectKey + " on rule stream " + ref.epoch() + ":" + ref.index() + " failed: " + cause,
                cause);
    }
}
