package dev.conduit.server.rules.runtime;

import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;

/**
 * 带栅栏的写入发现本实例已不再以该租约号持有流（被他人认领或租约过期）。
 * 处理线程收到后立即放弃该流：丢弃内存状态、不再写存档。
 */
public class LeaseLostException extends RuntimeException {

    public LeaseLostException(StreamRef ref, long token) {
        super("Lease on rule stream " + ref.epoch() + ":" + ref.index() + " (token " + token + ") is no longer held");
    }
}
