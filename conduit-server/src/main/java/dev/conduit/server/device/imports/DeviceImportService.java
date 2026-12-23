package dev.conduit.server.device.imports;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceKeyPolicy;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.gateway.GatewayBindingService;
import dev.conduit.server.device.imports.DeviceCsvParser.CsvRecord;
import dev.conduit.server.device.imports.DeviceCsvParser.ParsedCsv;
import dev.conduit.server.device.imports.DeviceImportDtos.CreatedDevice;
import dev.conduit.server.device.imports.DeviceImportDtos.ImportPreview;
import dev.conduit.server.device.imports.DeviceImportDtos.ImportResult;
import dev.conduit.server.device.imports.DeviceImportDtos.PreviewRow;
import dev.conduit.server.device.imports.DeviceImportDtos.RowError;
import dev.conduit.server.organization.Asset;
import dev.conduit.server.organization.AssetMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.product.ProductService;
import dev.conduit.server.security.KeyGenerator;
import dev.conduit.server.security.SecretHasher;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.DeviceKeyLookupMapper;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.LocalizedMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.TreeMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 设备 CSV 批量导入（V0.4-B）：预览（dryRun）与提交共用同一套校验，全部行校验完才返回；提交时只要有任一行错误就整批不创建，
 * 全部合格则在一个事务中创建并一次性返回明文密钥。
 * <p>
 * 可选列 gatewayKey（V0.4-D）：导入即把该行设备绑定为网关的子设备。网关须是本租户、范围内、属于 GATEWAY 产品的设备，
* 目标产品本身不能是 GATEWAY 产品，每台网关连同已有子设备不超过 {@value GatewayBindingService#MAX_SUB_DEVICES} 台；
* 都按行错误报告。提交时先锁网关行再重新计数，并发绑定不会突破上限。
* <p>
* 查询方式：一次查出文件涉及的站点、资产、Key、网关（不逐行查库）。站点与资产按当前授权上下文查询（enforce 下范围外与不存在同样查不到，
 * 统一报「站点不存在或无权限」，不透露站点是否存在）；Key 是否已被任意租户占用经系统模式的专用 Mapper 查询，
 * 只报「设备 Key 已被占用」，不透露属于哪个租户。
 * <p>
 * 日志：一次导入只记一行 INFO（产品、条数、操作人），不记行内容与密钥。
 */
@Service
public class DeviceImportService {

    private static final Logger log = LoggerFactory.getLogger(DeviceImportService.class);

    /** CSV 文件业务上限：1 MiB。 */
    static final int MAX_FILE_BYTES = 1024 * 1024;
    /** 数据行上限。 */
    static final int MAX_ROWS = 1000;
    /** 预览返回的前 N 行。 */
    static final int PREVIEW_ROWS = 20;
    /** 名称最大长度（与单台创建一致）。 */
    static final int MAX_NAME = 128;
    /** 允许的列名（小写）。 */
    private static final Set<String> COLUMNS = Set.of("name", "sitecode", "assetcode", "devicekey", "gatewaykey");

    static final String SITE_UNAVAILABLE = "站点不存在或无权限";

    private final ProductService products;
    private final SiteMapper sites;
    private final AssetMapper assets;
    private final DeviceMapper devices;
    private final ProductMapper productMapper;
    private final DeviceKeyPolicy keyPolicy;
    private final DeviceKeyLookupMapper keyLookup;
    private final KeyGenerator keys;
    private final SecretHasher hasher;
    private final TransactionTemplate tx;
    private final Clock clock;

    public DeviceImportService(ProductService products, SiteMapper sites, AssetMapper assets, DeviceMapper devices,
                               ProductMapper productMapper, DeviceKeyPolicy keyPolicy, DeviceKeyLookupMapper keyLookup, KeyGenerator keys,
                               SecretHasher hasher, TransactionTemplate tx, Clock clock) {
        this.products = products;
        this.sites = sites;
        this.assets = assets;
        this.devices = devices;
        this.productMapper = productMapper;
        this.keyPolicy = keyPolicy;
        this.keyLookup = keyLookup;
        this.keys = keys;
        this.hasher = hasher;
        this.tx = tx;
        this.clock = clock;
    }

    /** 通过校验的一行：解析结果加已解析的站点、资产与网关（gateway 为空表示直连）。 */
    private record ValidRow(int line, String name, Site site, Asset asset, String deviceKey, Device gateway) {
    }

    /** 校验结果：行总数、全部行错误、通过的行与预览行。 */
    private record Validation(int total, List<RowError> errors, List<ValidRow> valid, List<PreviewRow> preview) {
    }

    /**
     * 预览或提交一次导入。
     *
     * @param actor      操作人（只用于日志）
     * @param productKey 目标产品（不存在 404）
     * @param file       CSV 字节
     * @param dryRun     true 只预览，返回 {@link ImportPreview}；false 提交，返回 {@link ImportResult}
     * @return dryRun 为 true 时为 ImportPreview，否则为 ImportResult
     * @throws ApiException           400：FILE_TOO_LARGE、INVALID_CSV、UNKNOWN_COLUMN、MISSING_COLUMN、EMPTY_FILE、TOO_MANY_ROWS；
     *                                409 DEVICE_KEY_CONFLICT：提交时唯一约束冲突（并发导入或新建），整批已回滚
     * @throws ImportInvalidException 提交时存在行错误，整批未创建
     */
    public Object importCsv(AuthPrincipal actor, String productKey, byte[] file, boolean dryRun) {
        Product product = products.require(productKey);
        if (file.length > MAX_FILE_BYTES) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "CSV 文件不能超过 1 MiB", "FILE_TOO_LARGE");
        }
        Validation v = validate(product, DeviceCsvParser.parse(file));
        if (dryRun) {
            log.debug("Device import preview: product={}, rows={}, errors={}", productKey, v.total(), v.errors().size());
            return new ImportPreview(v.total(), v.valid().size(), v.errors(), v.preview());
        }
        if (!v.errors().isEmpty()) {
            throw new ImportInvalidException(v.errors());
        }
        ImportResult result = commit(product, v.valid());
        log.info("Device import committed: product={}, count={}, operator={}", productKey, result.created(),
                actor == null ? null : actor.username());
        return result;
    }

    /** 列检查、行数检查与逐行校验（站点 / 资产 / Key 各只批量查一次）。 */
    private Validation validate(Product product, ParsedCsv csv) {
        List<String> header = csv.header();
        if (header.isEmpty()) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "CSV 文件为空", "EMPTY_FILE");
        }
        List<String> unknown = header.stream().filter(c -> !COLUMNS.contains(c)).toList();
        if (!unknown.isEmpty()) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST,
                    "CSV 含未声明的列：" + String.join("、", unknown) + "（可用列：name、siteCode、assetCode、deviceKey、gatewayKey）",
                    "UNKNOWN_COLUMN");
        }
        if (!header.contains("name")) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "CSV 缺少必填列 name", "MISSING_COLUMN");
        }
        List<CsvRecord> records = csv.records();
        if (records.isEmpty()) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "CSV 没有数据行", "EMPTY_FILE");
        }
        if (records.size() > MAX_ROWS) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "数据行不能超过 " + MAX_ROWS + " 行，请分多次导入", "TOO_MANY_ROWS");
        }

        int nameIdx = header.indexOf("name");
        int siteIdx = header.indexOf("sitecode");
        int assetIdx = header.indexOf("assetcode");
        int keyIdx = header.indexOf("devicekey");
        int gatewayIdx = header.indexOf("gatewaykey");

        // 一次批量查出涉及的站点、资产与 Key
        Set<String> siteCodes = new HashSet<>();
        Set<String> assetCodes = new HashSet<>();
        Set<String> customKeys = new HashSet<>();
        Set<String> gatewayKeys = new HashSet<>();
        boolean needDefaultSite = false;
        for (CsvRecord r : records) {
            String site = cell(r, siteIdx);
            if (site.isEmpty()) {
                needDefaultSite = true;
            } else {
                siteCodes.add(site);
            }
            if (!cell(r, assetIdx).isEmpty()) {
                assetCodes.add(cell(r, assetIdx));
            }
            String key = cell(r, keyIdx);
            if (!key.isEmpty() && keyPolicy.checkCustom(key) == null) {
                customKeys.add(key);
            }
            if (!cell(r, gatewayIdx).isEmpty()) {
                gatewayKeys.add(cell(r, gatewayIdx));
            }
        }
        Map<String, Site> siteByCode = siteCodes.isEmpty() ? Map.of() : sites.selectList(
                new LambdaQueryWrapper<Site>().in(Site::getCode, siteCodes)).stream()
                .collect(Collectors.toMap(Site::getCode, s -> s));
        Site defaultSite = needDefaultSite
                ? sites.selectOne(new LambdaQueryWrapper<Site>().eq(Site::getIsDefault, true)) : null;
        Map<String, Asset> assetByCode = assetCodes.isEmpty() ? Map.of() : assets.selectList(
                new LambdaQueryWrapper<Asset>().in(Asset::getCode, assetCodes)).stream()
                .collect(Collectors.toMap(Asset::getCode, a -> a));
        // 网关：按 deviceKey 批量读（受租户与授权范围限定），连同产品节点类型与已有子设备数
        Map<String, Device> gatewayByKey = gatewayKeys.isEmpty() ? Map.of() : devices.selectList(
                new LambdaQueryWrapper<Device>().in(Device::getDeviceKey, gatewayKeys)).stream()
                .collect(Collectors.toMap(Device::getDeviceKey, d -> d));
        Map<Long, String> nodeTypeByProduct = gatewayByKey.isEmpty() ? Map.of()
                : productMapper.selectBatchIds(gatewayByKey.values().stream().map(Device::getProductId).distinct().toList())
                .stream().collect(Collectors.toMap(Product::getId, Product::getNodeType));
        Map<Long, Integer> existingChildren = new HashMap<>();
        if (!gatewayByKey.isEmpty()) {
            List<Long> gatewayIds = gatewayByKey.values().stream().map(Device::getId).toList();
            for (Map<String, Object> row : AuthorizationContext.unscoped(() -> devices.countChildrenByGateway(gatewayIds))) {
                existingChildren.put(((Number) row.get("gid")).longValue(), ((Number) row.get("cnt")).intValue());
            }
        }
        Map<Long, Integer> acceptedChildren = new HashMap<>();
        Set<String> reserved = keyPolicy.tombstoned(customKeys);
        Set<String> occupied = customKeys.isEmpty() ? Set.of() : new HashSet<>(TenantContext.callAsSystem(
                "device-import-key-check", () -> keyLookup.findExisting(customKeys)));

        List<RowError> errors = new ArrayList<>();
        List<ValidRow> valid = new ArrayList<>();
        List<PreviewRow> preview = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        for (CsvRecord r : records) {
            int before = errors.size();
            String name = cell(r, nameIdx);
            String siteCode = cell(r, siteIdx);
            String assetCode = cell(r, assetIdx);
            String key = cell(r, keyIdx);
            String gatewayKey = cell(r, gatewayIdx);
            if (preview.size() < PREVIEW_ROWS) {
                preview.add(new PreviewRow(r.line(), name, siteCode, assetCode, key, gatewayKey));
            }
            if (name.isEmpty()) {
                errors.add(new RowError(r.line(), "name", LocalizedMessage.of("message.legacy", "名称不能为空")));
            } else if (name.length() > MAX_NAME) {
                errors.add(new RowError(r.line(), "name", LocalizedMessage.of("message.legacy", "名称不能超过 " + MAX_NAME + " 个字符")));
            } else if (name.chars().anyMatch(Character::isISOControl)) {
                // NUL 等控制字符 PostgreSQL 拒绝存储（22021），提交时会变成没有行号的 409，所以在校验阶段就报行错误
                errors.add(new RowError(r.line(), "name", LocalizedMessage.of("message.legacy", "名称不能包含控制字符")));
            }
            Site site = siteCode.isEmpty() ? defaultSite : siteByCode.get(siteCode);
            if (site == null) {
                errors.add(new RowError(r.line(), "siteCode", LocalizedMessage.of("message.legacy", SITE_UNAVAILABLE)));
            }
            Asset asset = null;
            if (!assetCode.isEmpty()) {
                asset = assetByCode.get(assetCode);
                if (asset == null) {
                    errors.add(new RowError(r.line(), "assetCode", LocalizedMessage.of("message.legacy", "资产不存在或无权限")));
                } else if (site != null && !asset.getSiteId().equals(site.getId())) {
                    errors.add(new RowError(r.line(), "assetCode", LocalizedMessage.of("message.legacy", "资产不属于所选站点")));
                    asset = null;
                }
            }
            if (!key.isEmpty()) {
                String violation = keyPolicy.checkCustom(key);
                if (violation != null) {
                    errors.add(new RowError(r.line(), "deviceKey", LocalizedMessage.of("message.legacy", violation)));
                } else if (!seenKeys.add(key)) {
                    errors.add(new RowError(r.line(), "deviceKey", LocalizedMessage.of("message.legacy", "设备 Key 在文件中重复")));
                } else if (reserved.contains(key)) {
                    errors.add(new RowError(r.line(), "deviceKey", LocalizedMessage.of("message.legacy", "设备 Key 已被保留（曾属于已退役并删除的设备），不能复用")));
                } else if (occupied.contains(key)) {
                    errors.add(new RowError(r.line(), "deviceKey", LocalizedMessage.of("message.legacy", "设备 Key 已被占用")));
                }
            }
            Device gateway = null;
            if (!gatewayKey.isEmpty()) {
                gateway = gatewayByKey.get(gatewayKey);
                if (Product.GATEWAY.equals(product.getNodeType())) {
                    errors.add(new RowError(r.line(), "gatewayKey", LocalizedMessage.of("message.legacy", "网关产品下的设备不能绑定到网关")));
                    gateway = null;
                } else if (gateway == null) {
                    errors.add(new RowError(r.line(), "gatewayKey", LocalizedMessage.of("message.legacy", "网关不存在或无权限")));
                } else if (!Product.GATEWAY.equals(nodeTypeByProduct.get(gateway.getProductId()))) {
                    errors.add(new RowError(r.line(), "gatewayKey", LocalizedMessage.of("message.legacy", "该设备不是网关（所属产品不是网关类型）")));
                    gateway = null;
                }
            }
            if (errors.size() == before) {
                if (gateway != null) {
                    // 上限按「已有子设备 + 本文件中此前通过校验的行」判断
                    int count = existingChildren.getOrDefault(gateway.getId(), 0)
                            + acceptedChildren.getOrDefault(gateway.getId(), 0);
                    if (count >= GatewayBindingService.MAX_SUB_DEVICES) {
                        errors.add(new RowError(r.line(), "gatewayKey",
                                LocalizedMessage.of("message.legacy",
                                        "该网关的子设备已达上限 " + GatewayBindingService.MAX_SUB_DEVICES + " 台")));
                        continue;
                    }
                    acceptedChildren.merge(gateway.getId(), 1, Integer::sum);
                }
                valid.add(new ValidRow(r.line(), name, site, asset, key.isEmpty() ? null : key, gateway));
            }
        }
        return new Validation(records.size(), errors, valid, preview);
    }

    /** 取单元格；列不存在（表头没有该列）按空串。 */
    private static String cell(CsvRecord r, int idx) {
        return idx < 0 ? "" : r.cells().get(idx);
    }

    /**
     * 在一个事务中创建全部设备并返回明文密钥。事务内先复查保留表与本租户已有 Key（校验之后可能刚被并发占用），
     * 再逐台插入；跨租户的并发占用由 device_key 唯一约束兜底，任何冲突整批回滚并返回 409 DEVICE_KEY_CONFLICT。
     */
    private ImportResult commit(Product product, List<ValidRow> rows) {
        Set<String> given = rows.stream().map(ValidRow::deviceKey).filter(k -> k != null).collect(Collectors.toSet());
        List<String> generated = keyPolicy.generateBatch((int) rows.stream().filter(r -> r.deviceKey() == null).count(), given);
        Map<Integer, String> keyByLine = new HashMap<>();
        int g = 0;
        for (ValidRow r : rows) {
            keyByLine.put(r.line(), r.deviceKey() != null ? r.deviceKey() : generated.get(g++));
        }
        try {
            List<CreatedDevice> created = tx.execute(status -> {
                Set<String> all = new HashSet<>(keyByLine.values());
                if (!keyPolicy.tombstoned(all).isEmpty()
                        || devices.exists(new LambdaQueryWrapper<Device>().in(Device::getDeviceKey, all))) {
                    throw keyConflict();
                }
                lockGatewaysAndRecount(rows);
                List<CreatedDevice> out = new ArrayList<>();
                OffsetDateTime now = OffsetDateTime.now(clock);
                for (ValidRow r : rows) {
                    String secret = keys.deviceSecret();
                    String salt = hasher.newSalt();
                    Device d = new Device();
                    d.setProductId(product.getId());
                    d.setSiteId(r.site().getId());
                    d.setAssetId(r.asset() == null ? null : r.asset().getId());
                    d.setDeviceKey(keyByLine.get(r.line()));
                    d.setGatewayDeviceId(r.gateway() == null ? null : r.gateway().getId());
                    d.setName(r.name());
                    d.setSecretSalt(salt);
                    d.setSecretHash(hasher.hash(secret, salt));
                    d.setStatus(Device.ENABLED);
                    d.setSecretUpdatedAt(now);
                    devices.insert(d);
                    out.add(new CreatedDevice(d.getDeviceKey(), r.name(), r.site().getCode(),
                            r.asset() == null ? null : r.asset().getCode(), secret));
                }
                return out;
            });
            return new ImportResult(created.size(), created);
        } catch (DuplicateKeyException e) {
            throw keyConflict();
        }
    }

    /**
 * 提交事务内：按 id 升序锁定本次涉及的网关行（固定顺序避免与并发绑定死锁），再按全部子设备重新计数，
 * 已有子设备加本文件新增的超过上限则 400 TOO_MANY_SUB_DEVICES、整批回滚；网关已被并发删除则 409 GATEWAY_NOT_FOUND。
 * 校验阶段的计数不加锁，只作预览提示，上限以这里为准。
 */
private void lockGatewaysAndRecount(List<ValidRow> rows) {
    Map<Long, Integer> newChildren = new TreeMap<>();
    for (ValidRow r : rows) {
        if (r.gateway() != null) {
            newChildren.merge(r.gateway().getId(), 1, Integer::sum);
        }
    }
    for (Map.Entry<Long, Integer> e : newChildren.entrySet()) {
        if (devices.lockById(e.getKey()) == null) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "网关刚被删除，整批未导入，请重新预览", "GATEWAY_NOT_FOUND");
        }
        if (AuthorizationContext.unscoped(() -> devices.countChildren(e.getKey())) + e.getValue()
                    > GatewayBindingService.MAX_SUB_DEVICES) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST,
                    "每台网关最多 " + GatewayBindingService.MAX_SUB_DEVICES + " 台子设备，整批未导入",
                    "TOO_MANY_SUB_DEVICES");
        }
    }
}

private static ApiException keyConflict() {
        return ApiException.legacy(HttpStatus.CONFLICT, "设备 Key 刚被占用（并发导入或新建），整批未导入，请重新预览", "DEVICE_KEY_CONFLICT");
    }
}
