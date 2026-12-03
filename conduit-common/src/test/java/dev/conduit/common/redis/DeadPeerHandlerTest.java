package dev.conduit.common.redis;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link DeadPeerHandler} 单元测试：用可控时钟验证「有未答写出且超时才断开」，空闲连接与持续有响应的连接不受影响。
 */
class DeadPeerHandlerTest {

    static final long TIMEOUT = TimeUnit.SECONDS.toNanos(10);

    AtomicLong now;
    DeadPeerHandler handler;
    EmbeddedChannel channel;
    ChannelHandlerContext ctx;

    @BeforeEach
    void setUp() {
        now = new AtomicLong(TimeUnit.SECONDS.toNanos(1000));
        handler = new DeadPeerHandler(TIMEOUT, now::get);
        channel = new EmbeddedChannel(handler);
        ctx = channel.pipeline().context(handler);
    }

    void write() {
        channel.writeOutbound(Unpooled.wrappedBuffer(new byte[]{'*'}));
    }

    void read() {
        channel.writeInbound(Unpooled.wrappedBuffer(new byte[]{'+'}));
    }

    void advanceSeconds(long s) {
        now.addAndGet(TimeUnit.SECONDS.toNanos(s));
    }

    @Test
    void idleConnectionWithoutWritesIsNeverClosed() {
        advanceSeconds(3600);
        handler.check(ctx);
        assertThat(channel.isOpen()).isTrue();
    }

    @Test
    void unansweredWriteBeyondTimeoutClosesChannel() {
        write();
        advanceSeconds(11);
        handler.check(ctx);
        assertThat(channel.isOpen()).isFalse();
    }

    @Test
    void unansweredWriteWithinTimeoutKeepsChannel() {
        write();
        advanceSeconds(9);
        handler.check(ctx);
        assertThat(channel.isOpen()).isTrue();
    }

    @Test
    void anyReadResetsTheClock() {
        write();
        advanceSeconds(8);
        read();
        advanceSeconds(8);
        handler.check(ctx);
        assertThat(channel.isOpen()).isTrue();
        assertThat(handler.expired(now.get())).isFalse();
    }

    @Test
    void clockStartsAtFirstWriteAfterLastRead() {
        write();
        advanceSeconds(5);
        write();
        advanceSeconds(6);
        // 第一次写出已过去 11 秒，第二次写出不会把计时推后
        assertThat(handler.expired(now.get())).isTrue();
    }

    @Test
    void checkPeriodIsBounded() {
        assertThat(handler.checkPeriodNanos()).isEqualTo(TimeUnit.SECONDS.toNanos(1));
        assertThat(new DeadPeerHandler(TimeUnit.MILLISECONDS.toNanos(200), now::get).checkPeriodNanos())
                .isEqualTo(TimeUnit.MILLISECONDS.toNanos(100));
    }
}
