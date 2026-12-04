package dev.conduit.server.device;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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
import java.util.regex.Pattern;

/**
 * 设备 Key 规则：自定义 Key 的格式、保留前缀、保留表（已删除退役设备的 Key 永不复用），以及平台生成 Key 时避开保留表与已有设备。
 * 设备 Key 同时是 MQTT 用户名与 clientId，所以必须全平台唯一，且不能与 transport 的 clientId 前缀 {@code conduit} 冲突。
 */
@Component
public class DeviceKeyPolicy {

    /** 自定义 Key：4～32 位，首字符字母或数字，其余可含下划线、点、连字符。 */
    private static final Pattern CUSTOM = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{3,31}$");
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
     * @return 违规说明；合格为 null
     */
    public String checkCustom(String key) {
        if (key == null || !CUSTOM.matcher(key).matches()) {
            return "设备 Key 须为 4～32 位，以字母或数字开头，只含字母、数字、下划线、点和连字符";
        }
        if (key.toLowerCase(Locale.ROOT).startsWith("conduit")) {
            return "设备 Key 不能以 conduit 开头（平台保留前缀）";
        }
        return null;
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
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "生成设备 Key 失败，请重试");
        }
        return result;
    }
}
