package dev.conduit.collector.poll;

import java.io.Closeable;

/** 到现场一个地址的连接，由一个轮询线程使用；断了由实现自己在下次读取时重连。 */
public interface Connection extends Closeable {

    @Override
    void close();
}
