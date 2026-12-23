package dev.conduit.server.ota;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.ota.OtaDtos.CreateRequest;
import dev.conduit.server.ota.OtaDtos.PackageView;
import dev.conduit.server.ota.OtaDtos.StagingView;
import dev.conduit.server.ota.OtaDtos.UploadRequest;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductService;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 固件包管理（V0.4-C spec 第 3 节）：上传、列表、删除。产品经 {@link ProductService#require} 按当前租户查找，
 * 他租户或不存在的产品 404；权限（读 product.read、写 product.manage）由 PermissionGateFilter 与 SecurityConfig 判断。
 * <p>上传在一个事务内流式写入（{@link OtaPackageStore#write}）：先插入包行，再按块写内容，最后回填大小与 SHA-256；
 * 任一步失败整体回滚。上传与删除各记一行 INFO，不记文件内容与签名。
 * <p>选中即上传（2026-12-07 暂存上传设计）：{@link #stage} 只收文件、建 STAGED 包；{@link #create} 在锁住的暂存行上
 * 写版本等字段并改为 READY，不复制内容；{@link #discardStaging} 删除暂存。STAGED 包对列表、选包、查重、删除都不可见。
 */
@Service
public class OtaPackageService {

    private static final Logger log = LoggerFactory.getLogger(OtaPackageService.class);

    /** 请求里的期望 SHA-256：64 位十六进制，不区分大小写。 */
    private static final Pattern SHA256 = Pattern.compile("^[0-9A-Fa-f]{64}$");
    /** 包行插入时 sha256 的占位值，写完块后在同一事务内回填。 */
    private static final String SHA256_PLACEHOLDER = "0".repeat(64);
    /** 上传文件名为空（或只有路径）时的缺省名。 */
    static final String DEFAULT_FILE_NAME = "firmware.bin";

    static final int MAX_SIGN = 1024;
    static final int MAX_SIGN_ALG = 32;
    static final int MAX_DESCRIPTION = 256;

    private final ProductService products;
    private final OtaPackageMapper packages;
    private final OtaUpgradeMapper upgrades;
    private final OtaPackageStore store;
    private final TransactionTemplate tx;
    private final OtaProperties props;

    public OtaPackageService(ProductService products, OtaPackageMapper packages, OtaUpgradeMapper upgrades,
                             OtaPackageStore store, TransactionTemplate tx, OtaProperties props) {
        this.products = products;
        this.packages = packages;
        this.upgrades = upgrades;
        this.store = store;
        this.tx = tx;
        this.props = props;
    }

    /**
     * 上传固件包。判断顺序：产品 404 → 字段 400 INVALID_REQUEST → 版本重复 409 PACKAGE_VERSION_EXISTS →
     * 超限 400 FILE_TOO_LARGE / 空文件 400 EMPTY_FILE → 校验值不符 400 CHECKSUM_MISMATCH。
     * 文件内容从 {@link MultipartFile#getInputStream()} 按 1 MiB 读取写库，不整文件进内存。
     *
     * @param actor 上传人；用户名写入 created_by_name
     * @return 新包视图（不含内容）
     */
    public PackageView upload(AuthPrincipal actor, String productKey, UploadRequest req, MultipartFile file) {
        Product product = products.require(productKey);
        if (file == null) {
            throw invalid("请选择要上传的固件文件");
        }
        Fields f = validate(req);
        if (findByVersion(product.getId(), f.version()) != null) {
            throw versionExists(f.version());
        }
        checkFileSize(file);
        OtaPackage created = tx.execute(status -> {
            OtaPackage row = newRow(product, file, actor);
            row.setState(OtaPackage.READY);
            row.setVersion(f.version());
            row.setSign(f.sign());
            row.setSignAlg(f.signAlg());
            row.setDescription(f.description());
            try {
                packages.insert(row);
            } catch (DuplicateKeyException e) {
                // 并发上传同一版本：唯一约束兜底
                throw versionExists(f.version());
            }
            OtaPackageStore.Written written = writeContent(product, row, file);
            if (f.sha256() != null && !f.sha256().equals(written.sha256())) {
                throw checksumMismatch();
            }
            packages.finishUpload(row.getId(), written.size(), written.sha256());
            return packages.selectById(row.getId());
        });
        log.info("OTA package uploaded: product={} version={} size={} operator={}", productKey, created.getVersion(),
                created.getSizeBytes(), created.getCreatedByName());
        return PackageView.of(created);
    }

    /**
     * 暂存上传（选中文件即调用）：只收文件，一个事务内插入 STAGED 包、按 1 MiB 流式写块、回填大小与 SHA-256。
     * 判断顺序：产品 404 → 缺文件 400 INVALID_REQUEST → 超限 400 FILE_TOO_LARGE / 空文件 400 EMPTY_FILE。
     * 暂存超过 {@code conduit.ota.staging-ttl} 未保存由清扫删除。
     *
     * @return 暂存视图（id、文件名、大小、SHA-256）
     */
    public StagingView stage(AuthPrincipal actor, String productKey, MultipartFile file) {
        Product product = products.require(productKey);
        if (file == null) {
            throw invalid("请选择要上传的固件文件");
        }
        checkFileSize(file);
        OtaPackage staged = tx.execute(status -> {
            OtaPackage row = newRow(product, file, actor);
            row.setState(OtaPackage.STAGED);
            packages.insert(row);
            OtaPackageStore.Written written = writeContent(product, row, file);
            packages.finishUpload(row.getId(), written.size(), written.sha256());
            return packages.selectById(row.getId());
        });
        log.info("OTA package staged: product={} id={} size={} operator={}", productKey, staged.getId(),
                staged.getSizeBytes(), staged.getCreatedByName());
        return StagingView.of(staged);
    }

    /**
     * 把暂存包保存为正式包。判断顺序：产品 404 → 字段 400 INVALID_REQUEST（缺 stagingId 也是）→ 版本重复 409
     * PACKAGE_VERSION_EXISTS → 锁暂存行：不存在 / 已保存 / 已过期清理 / 属于其他产品 404 STAGING_NOT_FOUND →
     * 填了 SHA-256 且不符 400 CHECKSUM_MISMATCH（暂存保留，可改正后再保存）。只改一行，不复制文件内容。
     *
     * @return 新包视图
     */
    public PackageView create(AuthPrincipal actor, String productKey, CreateRequest req) {
        Product product = products.require(productKey);
        if (req == null || req.stagingId() == null) {
            throw invalid("请先选择固件文件并等待上传完成");
        }
        Fields f = validate(req.fields());
        if (findByVersion(product.getId(), f.version()) != null) {
            throw versionExists(f.version());
        }
        long id = req.stagingId();
        OtaPackage created = tx.execute(status -> {
            if (packages.lockStaged(id, product.getId()) == null) {
                throw stagingNotFound();
            }
            OtaPackage staged = packages.selectById(id);
            if (f.sha256() != null && !f.sha256().equals(staged.getSha256())) {
                throw checksumMismatch();
            }
            try {
                packages.promote(id, f.version(), f.sign(), f.signAlg(), f.description(),
                        actor == null ? null : actor.username());
            } catch (DuplicateKeyException e) {
                // 并发保存同一版本：唯一约束兜底
                throw versionExists(f.version());
            }
            return packages.selectById(id);
        });
        log.info("OTA package saved: product={} version={} id={} size={} operator={}", productKey,
                created.getVersion(), id, created.getSizeBytes(), created.getCreatedByName());
        return PackageView.of(created);
    }

    /**
     * 删除本产品的暂存包（换文件、取消或关闭对话框时调用），块级联删除。
     *
     * @throws ApiException 404 产品不存在、404 STAGING_NOT_FOUND（不存在、已保存或属于其他产品）
     */
    public void discardStaging(AuthPrincipal actor, String productKey, long id) {
        Product product = products.require(productKey);
        tx.executeWithoutResult(status -> {
            if (packages.lockStaged(id, product.getId()) == null) {
                throw stagingNotFound();
            }
            packages.deleteById(id);
        });
        log.debug("OTA staging discarded: product={} id={} operator={}", productKey, id,
                actor == null ? null : actor.username());
    }

    /**
     * 分页列出产品的固件包，按上传时间倒序（同一时刻按 id 倒序）。产品不存在 404。
     */
    public PageView<PackageView> list(String productKey, int page, int size) {
        Product product = products.require(productKey);
        Page<OtaPackage> result = packages.selectPage(new Page<>(page, size), new LambdaQueryWrapper<OtaPackage>()
                .eq(OtaPackage::getProductId, product.getId())
                .eq(OtaPackage::getState, OtaPackage.READY)
                .orderByDesc(OtaPackage::getCreatedAt)
                .orderByDesc(OtaPackage::getId));
        List<PackageView> items = result.getRecords().stream().map(PackageView::of).toList();
        return new PageView<>(items, result.getTotal(), page, size);
    }

    /**
     * 删除固件包（块级联删除）。在事务中锁包行后检查：有进行中（NOTIFIED / IN_PROGRESS）的升级引用它 → 409
     * PACKAGE_IN_USE；只被已结束的升级引用时照常删除，升级记录的 package_id 由外键置空、目标版本字符串保留。
     *
     * @throws ApiException 404 产品不存在、404 PACKAGE_NOT_FOUND（包不存在或不属于该产品）、409 PACKAGE_IN_USE
     */
    public void delete(AuthPrincipal actor, String productKey, long id) {
        Product product = products.require(productKey);
        OtaPackage deleted = tx.execute(status -> {
            OtaPackage pkg = packages.lockById(id) == null ? null : packages.selectById(id);
            if (pkg == null || !pkg.getProductId().equals(product.getId())
                    || !OtaPackage.READY.equals(pkg.getState())) {
                throw packageNotFound();
            }
            if (upgrades.existsActiveForPackage(id)) {
                throw ApiException.legacy(HttpStatus.CONFLICT, "该固件包正被进行中的升级使用，升级结束后才能删除",
                        "PACKAGE_IN_USE");
            }
            packages.deleteById(id);
            return pkg;
        });
        log.info("OTA package deleted: product={} version={} id={} operator={}", productKey, deleted.getVersion(), id,
                actor == null ? null : actor.username());
    }

    /**
     * 按产品与包 id 查固件包（发起升级时使用），在当前租户内。
     *
     * @return 包不存在、不属于该产品或仍是暂存时为空
     */
    public Optional<OtaPackage> findForProduct(long productId, long packageId) {
        return Optional.ofNullable(packages.selectOne(new LambdaQueryWrapper<OtaPackage>()
                .eq(OtaPackage::getId, packageId).eq(OtaPackage::getProductId, productId)
                .eq(OtaPackage::getState, OtaPackage.READY)));
    }

    /**
     * 按 id 批量取固件包的版本（批量任务视图显示目标版本），在当前租户内。
     *
     * @return 包 id → 版本；已删除的包不在结果中
     */
    public Map<Long, String> versions(Collection<Long> packageIds) {
        if (packageIds.isEmpty()) {
            return Map.of();
        }
        return packages.selectBatchIds(packageIds).stream()
                .collect(Collectors.toMap(OtaPackage::getId, OtaPackage::getVersion, (a, b) -> a));
    }

    /** 包不存在或不属于该产品的 404。 */
    static ApiException packageNotFound() {
        return ApiException.legacy(HttpStatus.NOT_FOUND, "固件包不存在", "PACKAGE_NOT_FOUND");
    }

    private static ApiException versionExists(String version) {
        return ApiException.legacy(HttpStatus.CONFLICT, "该产品已有版本为 " + version + " 的固件包", "PACKAGE_VERSION_EXISTS");
    }

    private OtaPackage findByVersion(long productId, String version) {
        return packages.selectOne(new LambdaQueryWrapper<OtaPackage>()
                .eq(OtaPackage::getProductId, productId).eq(OtaPackage::getVersion, version));
    }

    /** 规整后的元数据字段：空白视为未填，sha256 转小写。 */
    private record Fields(String version, String sha256, String sign, String signAlg, String description) {
    }

    /** 字段校验，不合格抛 400 INVALID_REQUEST（不读文件内容）。 */
    private static Fields validate(UploadRequest req) {
        String version = blankToNull(req.version());
        if (!OtaVersions.valid(version)) {
            throw invalid("版本号须为 1～32 位，字母或数字开头，只含字母、数字与 . _ + -");
        }
        String sha256 = blankToNull(req.sha256());
        if (sha256 != null && !SHA256.matcher(sha256).matches()) {
            throw invalid("校验值须为 64 位十六进制 SHA-256");
        }
        String sign = blankToNull(req.sign());
        String signAlg = blankToNull(req.signAlg());
        String description = blankToNull(req.description());
        if (sign != null && (sign.length() > MAX_SIGN || hasNul(sign))) {
            throw invalid("签名不能超过 " + MAX_SIGN + " 个字符");
        }
        if (sign != null && signAlg == null) {
            throw invalid("填写签名时必须同时填写签名算法");
        }
        if (sign == null && signAlg != null) {
            throw invalid("填写签名算法时必须同时填写签名");
        }
        if (signAlg != null && (signAlg.length() > MAX_SIGN_ALG || hasControl(signAlg))) {
            throw invalid("签名算法不能超过 " + MAX_SIGN_ALG + " 个字符，且不能含控制字符");
        }
        if (description != null && (description.codePointCount(0, description.length()) > MAX_DESCRIPTION
                || hasNul(description))) {
            throw invalid("说明不能超过 " + MAX_DESCRIPTION + " 个字符");
        }
        return new Fields(version, sha256 == null ? null : sha256.toLowerCase(Locale.ROOT), sign, signAlg,
                description);
    }

    /** 按声明大小先拒绝超限与空文件（实际写入时 {@link OtaPackageStore#write} 再按读到的字节判断一次）。 */
    private void checkFileSize(MultipartFile file) {
        long max = props.maxPackageBytes();
        if (file.getSize() > max) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "固件文件不能超过 " + OtaPackageStore.humanSize(max),
                    "FILE_TOO_LARGE");
        }
        if (file.getSize() == 0) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "固件文件不能为空", "EMPTY_FILE");
        }
    }

    /** 新包行的公共字段：文件名（去路径，空为缺省名）、大小与校验值占位、上传人。状态与版本由调用方填。 */
    private static OtaPackage newRow(Product product, MultipartFile file, AuthPrincipal actor) {
        String fileName = OtaVersions.sanitizeFileName(file.getOriginalFilename());
        OtaPackage row = new OtaPackage();
        row.setTenantId(product.getTenantId());
        row.setProductId(product.getId());
        row.setFileName(fileName.isEmpty() ? DEFAULT_FILE_NAME : fileName);
        row.setSizeBytes(0L);
        row.setSha256(SHA256_PLACEHOLDER);
        row.setCreatedByName(actor == null ? null : actor.username());
        return row;
    }

    /** 在调用方事务内把文件内容按块写入已插入的包行。 */
    private OtaPackageStore.Written writeContent(Product product, OtaPackage row, MultipartFile file) {
        try (InputStream in = file.getInputStream()) {
            return store.write(product.getTenantId(), row.getId(), in, props.maxPackageBytes());
        } catch (IOException e) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "无法读取上传的文件", "INVALID_REQUEST");
        }
    }

    private static ApiException checksumMismatch() {
        return ApiException.legacy(HttpStatus.BAD_REQUEST, "文件的 SHA-256 与填写的校验值不一致，请确认上传的文件",
                "CHECKSUM_MISMATCH");
    }

    private static ApiException stagingNotFound() {
        return ApiException.legacy(HttpStatus.NOT_FOUND, "上传的文件已过期或不存在，请重新选择文件", "STAGING_NOT_FOUND");
    }

    private static ApiException invalid(String detail) {
        return ApiException.legacy(HttpStatus.BAD_REQUEST, detail, "INVALID_REQUEST");
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    /** PostgreSQL 文本列不接受 NUL。 */
    private static boolean hasNul(String s) {
        return s.indexOf('\0') >= 0;
    }

    private static boolean hasControl(String s) {
        return s.chars().anyMatch(Character::isISOControl);
    }
}
