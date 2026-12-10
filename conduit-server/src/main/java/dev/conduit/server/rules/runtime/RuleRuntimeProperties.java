package dev.conduit.server.rules.runtime;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 规则运行时的配置（前缀 {@code conduit.rules.runtime}，spec 第 7 节）。
 *
 * <p>启动校验：全部为正数，且 {@code heartbeat < memberTtl < lease}。原因：成员要在心跳之间不被误判下线（heartbeat &lt; memberTtl）；
 * 实例失联后先被判下线、其流才在租约到期时被他人接手（memberTtl &lt; lease），否则配额按「已下线」重算后仍无流可领。
 *
 * @param enabled              是否运行本实例的规则运行时；关闭时不注册成员、不领流，入库与接口照常
 * @param poll                 分配器每轮（续期 + 抢占 / 让出）的间隔
 * @param heartbeat            成员心跳间隔
 * @param memberTtl            超过该时长未心跳即视为下线
 * @param lease                流租约时长
 * @param batch                每批读取条数
 * @param checkpointInterval   存档的时间间隔
 * @param checkpointMessages   存档的消息条数间隔
 */
@ConfigurationProperties(prefix = "conduit.rules.runtime")
public record RuleRuntimeProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("2s") Duration poll,
        @DefaultValue("5s") Duration heartbeat,
        @DefaultValue("15s") Duration memberTtl,
        @DefaultValue("30s") Duration lease,
        @DefaultValue("2000") int batch,
        @DefaultValue("5s") Duration checkpointInterval,
        @DefaultValue("50000") int checkpointMessages) {

    /** 校验数值为正与 heartbeat &lt; memberTtl &lt; lease，否则启动失败。 */
    public RuleRuntimeProperties {
        requirePositive("poll", poll);
        requirePositive("heartbeat", heartbeat);
        requirePositive("member-ttl", memberTtl);
        requirePositive("lease", lease);
        requirePositive("checkpoint-interval", checkpointInterval);
        if (batch <= 0) {
            throw new IllegalArgumentException("conduit.rules.runtime.batch 必须为正数（实际 " + batch + "）");
        }
        if (checkpointMessages <= 0) {
            throw new IllegalArgumentException(
                    "conduit.rules.runtime.checkpoint-messages 必须为正数（实际 " + checkpointMessages + "）");
        }
        if (heartbeat.compareTo(memberTtl) >= 0) {
            throw new IllegalArgumentException("conduit.rules.runtime.heartbeat 必须小于 member-ttl");
        }
        if (memberTtl.compareTo(lease) >= 0) {
            throw new IllegalArgumentException("conduit.rules.runtime.member-ttl 必须小于 lease");
        }
    }

    private static void requirePositive(String name, Duration d) {
        if (d == null || d.isNegative() || d.isZero()) {
            throw new IllegalArgumentException("conduit.rules.runtime." + name + " 必须为正数（实际 " + d + "）");
        }
    }
}
