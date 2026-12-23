package dev.conduit.server.device;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.common.device.DeviceKeyRules;
import dev.conduit.server.security.KeyGenerator;
import dev.conduit.server.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 设备 Key 规则：自定义 Key 的格式、保留前缀、保留表（已删除退役设备的 Key 永不复用），以及平台生成 Key 时避开保留表与已有设备。
 * 设备 Key 同时是 MQTT 用户名与 clientId，所以必须全平台唯一，且不能与 transport 的 clientId 前缀 {@code conduit} 冲突。
 */
@Component
public class DeviceKeyPolicy {

    /** 平台生成 Key 的最大尝试次数，用尽仍冲突按 500 处理。 */
    static final int MAX_GENERATE_ATTEMPTS = 5;

    private final KeyGenerator keys;
    private final DeviceKeyTombstoneMapper tombstones;
    private final DeviceMapper devices;

    public DeviceKeyPolicy(KeyGenerator keys, DeviceKeyTombstoneMapper tombstones, DeviceMapper devices) {
        this.keys = keys;
        this.tombstones = tombstones;
        this.devices = devices;
    }

    /**
     * 检查自定义 Key 的格式与保留前缀（不查库）。
     *
     * @return 违规类型；合格为 null
     */
    public DeviceKeyRules.Violation checkCustom(String key) {
        // 格式与保留前缀规则与 transport 共用（拆分网关批量报文时校验子设备 Key）
        return DeviceKeyRules.check(key);
    }

    /** 从给定 Key 中找出已在保留表中的（空集合直接返回空，不查库）。 */
    public Set<String> tombstoned(Collection<String> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(tombstones.findReserved(candidates));
    }

    /** 生成一个平台 Key，避开保留表与当前租户可见的已有设备。 */
    public String generate() {
        return generateBatch(1, Set.of()).getFirst();
    }

    /**
     * 一次生成 count 个互不相同的平台 Key：随机串不以 conduit 开头、不在保留表、不与 avoid 及当前租户可见的已有设备（同时受租户与授权范围过滤）重复。
     * 每一轮只用两次批量查询检查全部候选（不逐个查库）；冲突的候选下一轮重新生成，最多 5 轮，用尽抛 500
     * （概率可忽略，出现说明随机源或数据异常）。跨租户的重复由 device_key 唯一约束兜底。
     *
     * @param count 需要的个数
     * @param avoid 调用方已占用的 Key
     */
    public List<String> generateBatch(int count, Collection<String> avoid) {
        List<String> result = new ArrayList<>(count);
        Set<String> taken = new HashSet<>(avoid);
        for (int round = 0; round < MAX_GENERATE_ATTEMPTS && result.size() < count; round++) {
            Set<String> candidates = new LinkedHashSet<>();
            for (int i = result.size(); i < count; i++) {
                String candidate = keys.deviceKey();
                if (!candidate.toLowerCase(Locale.ROOT).startsWith("conduit") && !taken.contains(candidate)) {
                    candidates.add(candidate);
                }
            }
            if (candidates.isEmpty()) {
                continue;
            }
            Set<String> bad = new HashSet<>(tombstoned(candidates));
            devices.selectList(new LambdaQueryWrapper<Device>().select(Device::getDeviceKey)
                    .in(Device::getDeviceKey, candidates)).forEach(d -> bad.add(d.getDeviceKey()));
            for (String candidate : candidates) {
                if (!bad.contains(candidate) && result.size() < count) {
                    result.add(candidate);
                    taken.add(candidate);
                }
            }
        }
        if (result.size() < count) {
            throw ApiException.of(HttpStatus.INTERNAL_SERVER_ERROR, "DEVICE_KEY_GENERATION_FAILED");
        }
        return result;
    }
}
