package dev.conduit.server.device.gateway;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「代理过子设备的网关」的 Key 集合（Redis set {@code conduit:gateway:keys}，V0.4-D）：流水线处理直连断开事件时，
 * 只对集合里的 Key 做网关掉线级联（查 PostgreSQL），其余断开一次 {@code SMISMEMBER} 即确认，<b>普通设备的断开从不碰数据库</b>。
 *
 * <p>为什么够用：级联只对「经该网关在线」的子设备有作用，而子设备经网关在线，必须先有一条经该网关、通过绑定校验的子设备消息
 * （login 或属性）被流水线处理；流水线在处理那一批时把网关 Key 加入集合。因此需要级联的网关一定在集合里，不需要在
 * 建设备、导入、改产品时维护，也不需要启动时重建。集合只增不减，例外是删除仍有子设备的网关时移除（见
 * {@link GatewayPresenceCascade#onUnbound}）；残留的 Key（网关先解绑全部子设备再删除，Key 又被普通设备复用）只让那台设备的
 * 断开多一次查询，结果仍正确。
 *
 * <p>只在通过绑定校验之后加入（伪造 {@code up/sub/*} 的普通设备进不来）。Redis 中的值不是平台级凭据，只是「是否值得去查」的提示，
 * 子设备仍以 PostgreSQL 绑定关系为准。与在线状态同在一个 Redis：Redis 数据丢失时在线状态一并丢失，没有需要级联的子设备。
 */
@Component
public class GatewayKeyRegistry {

    /** 集合的 Redis key。 */
    public static final String KEY = "conduit:gateway:keys";

    private final StringRedisTemplate redis;

    public GatewayKeyRegistry(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 把已确认是网关的 Key 加入集合（幂等）；空集合不发命令。Redis 异常原样抛出。 */
    public void addAll(Collection<String> gatewayKeys) {
        if (gatewayKeys.isEmpty()) {
            return;
        }
        redis.opsForSet().add(KEY, gatewayKeys.toArray(String[]::new));
    }

    /**
     * 从一组设备 Key 中筛出在集合里的（一次 {@code SMISMEMBER}）；空集合返回空集合、不发命令。Redis 异常原样抛出。
     */
    public Set<String> members(Collection<String> deviceKeys) {
        if (deviceKeys.isEmpty()) {
            return Set.of();
        }
        List<String> keys = new ArrayList<>(new LinkedHashSet<>(deviceKeys));
        Map<Object, Boolean> found = redis.opsForSet().isMember(KEY, keys.toArray());
        Set<String> members = new LinkedHashSet<>();
        if (found != null) {
            for (String k : keys) {
                if (Boolean.TRUE.equals(found.get(k))) {
                    members.add(k);
                }
            }
        }
        return members;
    }

    /** 从集合移除一个 Key（删除网关时）。Redis 异常原样抛出。 */
    public void remove(String gatewayKey) {
        redis.opsForSet().remove(KEY, gatewayKey);
    }
}
