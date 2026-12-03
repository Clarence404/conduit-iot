package dev.conduit.common.redis;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Redis 连接的死对端检测（Netty 处理器，加在 Lettuce 管道最前端，看到的是原始字节）。
 *
 * <p>为什么需要：对端整机断电或网络黑洞时内核收不到 RST，已发出的请求只会按 TCP 重传规则重试约 15 分钟才报错；
 * Lettuce 的命令超时只让该命令失败、不关闭连接，哨兵模式下也只有重连时才重新查询主库。于是应用会一直绑在已死的旧主库上。
 * 本处理器在「写出请求后超过 timeout 仍未收到任何字节」时关闭连接，触发 Lettuce 自动重连（并经哨兵找到新主库）。
 *
 * <p>判定只针对有未答请求的连接：空闲连接没有写出就不会被关闭（由 TCP keepalive 负责）。
 * 计时从「上次收到字节之后的第一次写出」开始，收到任何字节即清零；连接上持续有响应时不会误判。
 * 阻塞命令（XREADGROUP BLOCK 1s）在等待期间没有响应，所以 timeout 必须明显大于最长阻塞时间。
 *
 * <p>线程模型：所有回调与定时检查都在该连接的 EventLoop 线程上执行，字段无需同步。
 */
public class DeadPeerHandler extends ChannelDuplexHandler {

    private static final Logger log = LoggerFactory.getLogger(DeadPeerHandler.class);

    private final long timeoutNanos;
    private final LongSupplier clock;
    /** 自上次收到字节以来第一次写出的时刻；0 表示没有未答的写出。 */
    private long awaitingSince;
    private ScheduledFuture<?> checkTask;

    /**
     * @param timeoutNanos 判定死连接的时长（纳秒），必须大于 0
     * @param clock        单调时钟（纳秒），测试可替换
     */
    public DeadPeerHandler(long timeoutNanos, LongSupplier clock) {
        if (timeoutNanos <= 0) {
            throw new IllegalArgumentException("timeoutNanos must be positive");
        }
        this.timeoutNanos = timeoutNanos;
        this.clock = clock;
    }

    /** 检查周期：timeout 的 1/4，介于 100 毫秒与 1 秒之间。 */
    long checkPeriodNanos() {
        return Math.max(TimeUnit.MILLISECONDS.toNanos(100), Math.min(TimeUnit.SECONDS.toNanos(1), timeoutNanos / 4));
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        if (ctx.channel().isActive()) {
            startChecking(ctx);
        }
        super.handlerAdded(ctx);
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        startChecking(ctx);
        super.channelActive(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        stopChecking();
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        stopChecking();
        super.handlerRemoved(ctx);
    }

    /** 写出请求：若此前没有未答的写出，从现在开始计时。 */
    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (awaitingSince == 0) {
            awaitingSince = nonZero(clock.getAsLong());
        }
        super.write(ctx, msg, promise);
    }

    /** 收到任何字节即说明对端仍活着，清零计时。 */
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        awaitingSince = 0;
        super.channelRead(ctx, msg);
    }

    /**
     * 判断当前是否已超时。
     *
     * @param now 当前时刻（纳秒，与 clock 同一时基）
     * @return 有未答的写出且等待时长超过 timeout 时为 true
     */
    boolean expired(long now) {
        return awaitingSince != 0 && now - awaitingSince > timeoutNanos;
    }

    private void startChecking(ChannelHandlerContext ctx) {
        if (checkTask != null) {
            return;
        }
        long period = checkPeriodNanos();
        checkTask = ctx.executor().scheduleAtFixedRate(() -> check(ctx), period, period, TimeUnit.NANOSECONDS);
    }

    private void stopChecking() {
        if (checkTask != null) {
            checkTask.cancel(false);
            checkTask = null;
        }
    }

    /** 定时检查：超时则关闭连接，由 Lettuce 的重连机制接手。 */
    void check(ChannelHandlerContext ctx) {
        long now = clock.getAsLong();
        if (expired(now) && ctx.channel().isActive()) {
            log.warn("Redis 连接 {} 已发出请求 {} 毫秒未收到任何响应，判定对端失联，断开后重连",
                    ctx.channel().remoteAddress(), TimeUnit.NANOSECONDS.toMillis(now - awaitingSince));
            awaitingSince = 0;
            stopChecking();
            ctx.close();
        }
    }

    private static long nonZero(long t) {
        return t == 0 ? 1 : t;
    }
}
