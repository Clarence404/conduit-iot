package dev.conduit.server.device;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import dev.conduit.server.alarm.DeviceScopeCache;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.device.DeviceDtos.BatchAssignRequest;
import dev.conduit.server.device.DeviceDtos.BatchAssignResult;
import dev.conduit.server.organization.Asset;
import dev.conduit.server.organization.AssetMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 批量调整设备归属 {@code POST /api/v1/devices/assignment/batch}（V0.6-A spec 3.4）：把一组设备移到同一站点或站点内资产，
 * 规则与单台 {@code PUT /devices/{key}/assignment} 相同（资产须属于目标站点，产品归属不变）。
 * <p>全有或全无：一个事务内按 Key 一次查设备 → 校验目标 → 按 id 升序 {@code for update} 锁设备行 → 锁后重读逐台判断，
 * 收集全部失败项后整体抛出，否则一条 {@code update … where id in (…)}。固定升序加锁只保证批量归属请求之间不会互相死锁：
 * 网关绑定 / 解绑先锁网关、再锁子设备，与本请求的加锁顺序可能相反，PostgreSQL 检测到死锁时可能选本请求回滚；
 * 死锁或锁等待失败（{@link DeadlockLoserDataAccessException} / {@link CannotAcquireLockException}）映射为
 * 409 {@code ASSIGNMENT_CONFLICT}「设备正被其他操作修改，请重试」，整体未改动。
 * <p>范围：请求在网关登记为 {@code device.manage}，源设备、目标站点与资产都在该授权上下文中查询，拦截器限定授权范围且只含
 * 启用中的站点与项目；查不到的源设备记 {@code DEVICE_NOT_FOUND}（与不存在不区分），目标站点查不到 404 {@code SITE_NOT_FOUND}。
 * <p>不做任何网关相关校验，也不改 {@code gateway_device_id}：子设备可以与网关不在同一站点（V0.4-D spec 5.2）。
 */
@Service
public class DeviceAssignmentService {

    /** 加锁冲突（死锁被选为回滚方或锁等待失败）。 */
    static final String ASSIGNMENT_CONFLICT = "ASSIGNMENT_CONFLICT";

    /** 一次最多调整的设备数（去重后）。 */
    static final int MAX_DEVICES = 200;

    private static final Logger log = LoggerFactory.getLogger(DeviceAssignmentService.class);

    private final DeviceMapper devices;
    private final SiteMapper sites;
    private final AssetMapper assets;
    private final TransactionTemplate tx;
    private final DeviceScopeCache scopeCache;
    private final Clock clock;

    public DeviceAssignmentService(DeviceMapper devices, SiteMapper sites, AssetMapper assets, TransactionTemplate tx,
                                   DeviceScopeCache scopeCache, Clock clock) {
        this.devices = devices;
        this.sites = sites;
        this.assets = assets;
        this.tx = tx;
        this.scopeCache = scopeCache;
        this.clock = clock;
    }

    /**
     * 批量调整归属。已在目标位置的设备计为未变化，不报错。成功后使被移动设备的告警范围映射缓存失效，并记一行 INFO（不列 Key）。
     *
     * @param actor   操作人（只用于日志）
     * @param request Key 列表（去重后 1～200）、目标站点（必填）与可选资产
     * @return 移动与未变化的台数
     * @throws ApiException 400 {@code INVALID_REQUEST} / {@code TOO_MANY_DEVICES}（字段）；404 {@code SITE_NOT_FOUND} /
     *                      {@code ASSET_NOT_FOUND}；400 {@code ASSET_NOT_IN_SITE}；400 {@code ASSIGNMENT_INVALID}（带
     *                      {@code errors: [{deviceKey, code}]}，code 为 {@code DEVICE_NOT_FOUND} / {@code DEVICE_RETIRED}，整体回滚）；
     *                      409 {@code ASSIGNMENT_CONFLICT}（与其他操作加锁冲突，整体回滚，可重试）
     */
    public BatchAssignResult assign(AuthPrincipal actor, BatchAssignRequest request) {
        List<String> keys = validate(request);
        Outcome outcome;
        try {
            outcome = tx.execute(status -> apply(keys, request.siteCode().trim(), blankToNull(request.assetCode())));
        } catch (DeadlockLoserDataAccessException | CannotAcquireLockException e) {
            // 与其他按不同顺序锁设备行的操作（如网关绑定 / 解绑）冲突，事务已整体回滚
            log.warn("Batch device assignment lock conflict: devices={} by={} error={}", keys.size(), actor.username(),
                    e.getClass().getSimpleName());
            throw ApiException.legacy(HttpStatus.CONFLICT, "设备正被其他操作修改，请重试", ASSIGNMENT_CONFLICT);
        }
        outcome.moved().forEach(scopeCache::invalidate);
        log.info("Batch device assignment: devices={} changed={} unchanged={} site={} asset={} by={}",
                keys.size(), outcome.moved().size(), outcome.unchanged(), outcome.siteCode(), outcome.assetCode(),
                actor.username());
        return new BatchAssignResult(outcome.moved().size(), outcome.unchanged());
    }

    /** 字段校验：Key 非空白、去重后 1～200 个，站点必填。返回按首次出现顺序去重的 Key。 */
    private static List<String> validate(BatchAssignRequest request) {
        if (request == null || request.deviceKeys() == null || request.deviceKeys().isEmpty()) {
            throw invalid("请选择要调整的设备");
        }
        if (request.siteCode() == null || request.siteCode().isBlank()) {
            throw invalid("请选择目标站点");
        }
        Set<String> keys = new LinkedHashSet<>();
        for (String key : request.deviceKeys()) {
            if (key == null || key.isBlank()) {
                throw invalid("设备 Key 不能为空");
            }
            keys.add(key);
        }
        if (keys.size() > MAX_DEVICES) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "一次最多调整 " + MAX_DEVICES + " 台设备", "TOO_MANY_DEVICES");
        }
        return List.copyOf(keys);
    }

    /** 事务内的校验与更新；任何失败抛出即回滚。 */
    private Outcome apply(List<String> keys, String siteCode, String assetCode) {
        Site site = sites.selectOne(new LambdaQueryWrapper<Site>().eq(Site::getCode, siteCode));
        if (site == null) {
            throw ApiException.legacy(HttpStatus.NOT_FOUND, "目标站点不存在或无权限", "SITE_NOT_FOUND");
        }
        Asset asset = null;
        if (assetCode != null) {
            asset = assets.selectOne(new LambdaQueryWrapper<Asset>().eq(Asset::getCode, assetCode));
            if (asset == null) {
                throw ApiException.legacy(HttpStatus.NOT_FOUND, "目标资产不存在或无权限", "ASSET_NOT_FOUND");
            }
            if (!asset.getSiteId().equals(site.getId())) {
                throw ApiException.legacy(HttpStatus.BAD_REQUEST, "资产不属于所选站点", "ASSET_NOT_IN_SITE");
            }
        }
        Long assetId = asset == null ? null : asset.getId();

        // 一次查出（拦截器按 device.manage 限定范围）→ 升序加锁 → 锁后重读，判断以锁后的状态为准
        List<Long> found = devices.selectList(new LambdaQueryWrapper<Device>().select(Device::getId)
                .in(Device::getDeviceKey, keys)).stream().map(Device::getId).sorted().toList();
        Map<String, Device> locked = Map.of();
        if (!found.isEmpty()) {
            List<Long> ids = devices.lockByIds(found);
            if (!ids.isEmpty()) {
                locked = devices.selectBatchIds(ids).stream()
                        .collect(Collectors.toMap(Device::getDeviceKey, Function.identity()));
            }
        }
        List<Map<String, String>> errors = new ArrayList<>();
        List<Device> toMove = new ArrayList<>();
        int unchanged = 0;
        for (String key : keys) {
            Device d = locked.get(key);
            if (d == null) {
                errors.add(error(key, "DEVICE_NOT_FOUND"));
            } else if (Device.RETIRED.equals(d.getStatus())) {
                errors.add(error(key, "DEVICE_RETIRED"));
            } else if (site.getId().equals(d.getSiteId()) && Objects.equals(assetId, d.getAssetId())) {
                unchanged++;
            } else {
                toMove.add(d);
            }
        }
        if (!errors.isEmpty()) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "部分设备无法调整归属，未做任何改动", "ASSIGNMENT_INVALID")
                    .with("errors", errors);
        }
        if (!toMove.isEmpty()) {
            devices.update(null, new LambdaUpdateWrapper<Device>()
                    .in(Device::getId, toMove.stream().map(Device::getId).toList())
                    .set(Device::getSiteId, site.getId())
                    .set(Device::getAssetId, assetId)
                    .set(Device::getUpdatedAt, OffsetDateTime.now(clock)));
        }
        return new Outcome(toMove.stream().map(Device::getDeviceKey).toList(), unchanged, site.getCode(),
                asset == null ? null : asset.getCode());
    }

    private static Map<String, String> error(String deviceKey, String code) {
        Map<String, String> e = new LinkedHashMap<>();
        e.put("deviceKey", deviceKey);
        e.put("code", code);
        return e;
    }

    private static ApiException invalid(String detail) {
        return ApiException.legacy(HttpStatus.BAD_REQUEST, detail, "INVALID_REQUEST");
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** 事务结果：被移动设备的 Key（用于提交后失效缓存）、未变化台数与目标编码（用于日志）。 */
    private record Outcome(List<String> moved, int unchanged, String siteCode, String assetCode) {
    }
}
