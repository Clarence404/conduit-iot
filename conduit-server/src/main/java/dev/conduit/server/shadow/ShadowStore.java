package dev.conduit.server.shadow;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 设备影子存储：封装 {@link DeviceShadowMapper}，提供锁行创建、期望值保存、确认 / 拒绝与重发认领。
 * 除重发扫描（见 ShadowSweepMapper）外，都在调用方绑定的租户上下文中执行，受租户拦截器过滤。
 * 确认、拒绝与认领都是带条件的原子 UPDATE，返回值表示是否真的改了行，调用方据此判断乱序 / 重复 / 竞争。
 */
@Component
public class ShadowStore {

    private final DeviceShadowMapper mapper;

    public ShadowStore(DeviceShadowMapper mapper) {
        this.mapper = mapper;
    }

    /** 读取设备的影子；没有设过期望值的设备没有行。 */
    public Optional<DeviceShadow> find(long deviceId) {
        return Optional.ofNullable(mapper.selectById(deviceId));
    }

    /**
     * 当前租户内，给定设备中影子尚待确认且当前版本未被拒绝的设备（上线触发补发用）。空集合不查库。
     */
    public List<DeviceShadowMapper.UnackedDevice> findUnacked(Collection<String> deviceKeys) {
        if (deviceKeys.isEmpty()) {
            return List.of();
        }
        return mapper.findUnacked(deviceKeys);
    }

    /**
     * 锁定并返回设备影子行；没有行时先插入 version 0 的空影子（并发创建安全）。
     * 必须在事务内调用：行锁持续到事务结束，串行化同一设备期望值的修改。
     */
    @Transactional
    public DeviceShadow lockOrCreate(long tenantId, long deviceId) {
        mapper.insertIfAbsent(tenantId, deviceId);
        DeviceShadow locked = mapper.lockById(deviceId);
        if (locked == null) {
            throw new IllegalStateException("设备影子行不存在（设备已被删除或不属于当前租户）: " + deviceId);
        }
        return locked;
    }

    /** 写入新的期望值文档与版本号（调用方已持有行锁并算好新版本）。 */
    public void saveDesired(long deviceId, Map<String, DesiredEntry> desired, long newVersion) {
        mapper.saveDesired(deviceId, new LinkedHashMap<>(desired), newVersion);
    }

    /**
     * 记录设备对 version 的成功确认。仅当 version 高于已确认版本且不超过当前版本时推进，
     * 并在已确认版本不低于记录的拒绝版本时清除拒绝；旧版本晚到、重复确认返回 false 且不改行。
     */
    public boolean applyAck(long tenantId, long deviceId, long version, Instant at) {
        return mapper.applyAck(tenantId, deviceId, version, utc(at)) > 0;
    }

    /**
     * 记录设备对 version 的拒绝（code 非 0）。仅当 version 高于已确认版本、不超过当前版本且不低于已记录的拒绝版本时记录；
     * 较旧的拒绝不覆盖较新的，内容完全相同的重复拒绝不改行。返回是否改了行。
     */
    public boolean applyReject(long tenantId, long deviceId, long version, int code, String message, String property,
                               Instant at) {
        return mapper.applyReject(tenantId, deviceId, version, code, message, property, utc(at)) > 0;
    }

    /**
     * 原子认领一次下发。文档版本仍为 version 时：与上次下发的版本不同则下发次数归 1；
     * 同一版本须 last_sent_at 为空或早于 notSentSince 才认领（次数 +1）。
     * 两个调用方同时以同一阈值调用，只有一个返回 true；返回 false 表示别人已认领或版本已变，调用方不应下发。
     */
    public boolean markSent(long deviceId, long version, Instant at, Instant notSentSince) {
        return mapper.markSent(deviceId, version, utc(at), utc(notSentSince)) > 0;
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
