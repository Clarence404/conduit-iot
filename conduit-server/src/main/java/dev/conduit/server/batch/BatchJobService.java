package dev.conduit.server.batch;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.batch.BatchJobDtos.BatchItemView;
import dev.conduit.server.batch.BatchJobDtos.BatchJobView;
import dev.conduit.server.batch.BatchJobDtos.Counts;
import dev.conduit.server.batch.BatchJobDtos.ThresholdSample;
import dev.conduit.server.batch.BatchJobDtos.CreateBatchJobRequest;
import dev.conduit.server.batch.BatchJobDtos.DeviceBrief;
import dev.conduit.server.batch.BatchJobDtos.PreviewRequest;
import dev.conduit.server.batch.BatchJobDtos.PreviewView;
import dev.conduit.server.batch.BatchJobDtos.UpgradePayload;
import dev.conduit.server.batch.BatchTargetResolver.TargetScope;
import dev.conduit.server.command.CommandService;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.ota.OtaPackageService;
import dev.conduit.server.ota.OtaProperties;
import dev.conduit.server.ota.OtaUpgradeService;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.product.ProductService;
import dev.conduit.server.shadow.ShadowService;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 批量任务的创建、查询与控制（V0.4-A3 spec 6）。执行在后台执行器中进行，不在本类。
 * <p><b>范围</b>：batch_job 没有现成的范围拦截，可见性在本类按任务范围显式判断（{@link BatchAccess}）：
 * enforce 模式下读要 batch.read、控制要 batch.manage，任务范围外一律 404；shadow 模式按旧路径矩阵（SecurityConfig：
 * 租户管理员可管、只读可看），本类只按租户过滤。
 * <p><b>计数归属</b>：接口只在两处改计数——创建（全部计入待执行）与「无存活执行者时取消」（待执行 → 跳过，
 * 增减量取同一事务中设备记录 UPDATE 的实际行数）；其余计数由执行器在改写设备记录的同一事务中相对增减。
 * <p>创建、暂停、继续、取消各记一行 INFO（任务 id、租户、操作人），不记载荷值。
 */
@Service
public class BatchJobService {

    private static final Logger log = LoggerFactory.getLogger(BatchJobService.class);

    /** 预览返回的设备数。 */
    static final int PREVIEW_SAMPLE = 20;
    /** 失败率阈值的最少样本数（spec 4.1）。 */
    static final int MIN_SAMPLES_FOR_THRESHOLD = 10;
    /** 名称最大字符数（按 Unicode 字符计，与数据库 char_length 一致）。 */
    static final int MAX_NAME = 64;
    private static final String DEVICE_READ = "device.read";

    private final BatchJobMapper jobs;
    private final BatchJobItemMapper items;
    private final BatchTargetResolver resolver;
    private final ProductService productService;
    private final ProductMapper products;
    private final DeviceMapper devices;
    private final ShadowService shadows;
    private final CommandService commands;
    private final PresenceStore presence;
    private final OtaPackageService packages;
    private final OtaProperties otaProps;
    private final TenantMapper tenants;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;
    private final BatchProperties props;

    public BatchJobService(BatchJobMapper jobs, BatchJobItemMapper items, BatchTargetResolver resolver,
                           ProductService productService, ProductMapper products, DeviceMapper devices,
                           ShadowService shadows, CommandService commands, PresenceStore presence,
                           OtaPackageService packages, OtaProperties otaProps, TenantMapper tenants,
                           TransactionTemplate tx, ObjectMapper json, Clock clock, BatchProperties props) {
        this.jobs = jobs;
        this.items = items;
        this.resolver = resolver;
        this.productService = productService;
        this.products = products;
        this.devices = devices;
        this.shadows = shadows;
        this.commands = commands;
        this.presence = presence;
        this.packages = packages;
        this.otaProps = otaProps;
        this.tenants = tenants;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
        this.props = props;
    }

    /** 校验并补齐默认值后的创建参数。 */
    record Params(String name, BatchJobType type, String productKey, int rate, int maxInFlight, int canarySize,
                  int failureThreshold, int deadlineHours) {
    }

    /**
     * 字段格式校验（spec 6.2 第 1 步），null 取默认值。
     *
     * @throws ApiException 400：名称为空或超过 64 字符、类型未知、产品为空、数值参数越界、载荷不是对象
     */
    static Params validate(CreateBatchJobRequest r) {
        if (r == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "bodyEmpty");
        }
        String name = r.name() == null ? "" : r.name().strip();
        int length = name.codePointCount(0, name.length());
        if (length < 1 || length > MAX_NAME) {
            throw ApiException.badRequest("INVALID_REQUEST", "batchJobNameLength", MAX_NAME);
        }
        BatchJobType type = parseType(r.type(), null);
        if (r.productKey() == null || r.productKey().isBlank()) {
            throw ApiException.badRequest("INVALID_REQUEST", "productRequired");
        }
        // ROTATE_SECRET 的载荷缺省或 {}，其余形态由 normalizePayload 报 INVALID_PAYLOAD
        if (type != BatchJobType.ROTATE_SECRET && (r.payload() == null || !r.payload().isObject())) {
            throw ApiException.badRequest("INVALID_REQUEST", "payloadNotObject");
        }
        return new Params(name, type, r.productKey(),
                range("rate", r.rate(), 10, 1, 100),
                range("maxInFlight", r.maxInFlight(), 100, 1, 1000),
                range("canarySize", r.canarySize(), 0, 0, 10000),
                range("failureThreshold", r.failureThreshold(), 20, 0, 100),
                range("deadlineHours", r.deadlineHours(), 24, 1, 72));
    }

    /**
     * 解析任务类型名。
     *
     * @param defaultType 名称为 null 时的缺省类型；缺省为 null 时 null 名称按非法处理
     * @throws ApiException 400：名称不是任何一种类型
     */
    static BatchJobType parseType(String name, BatchJobType defaultType) {
        if (name == null && defaultType != null) {
            return defaultType;
        }
        return Arrays.stream(BatchJobType.values()).filter(t -> t.name().equals(name)).findFirst()
                .orElseThrow(() -> ApiException.badRequest("INVALID_REQUEST", "batchJobType",
                        Arrays.stream(BatchJobType.values()).map(Enum::name).toList()));
    }

    private static int range(String field, Integer value, int defaultValue, int min, int max) {
        int v = value == null ? defaultValue : value;
        if (v < min || v > max) {
            throw ApiException.badRequest("INVALID_REQUEST", "fieldRange", field, min, max);
        }
        return v;
    }

    /**
     * 圈选预览：要求 batch.manage 覆盖圈选范围（同创建），返回匹配台数与按 device_key 排序的前 20 台。
     * 在线状态读失败时各设备的 online 为 null，不影响预览。
     *
     * @throws ApiException 400 产品为空 / 类型非法；404 产品不存在；503 OTA_NOT_CONFIGURED（UPGRADE_FIRMWARE 且平台未配置
     *                      下载地址，在产品检查之后、圈选之前）
     */
    public PreviewView preview(PreviewRequest request) {
        if (request == null || request.productKey() == null || request.productKey().isBlank()) {
            throw ApiException.badRequest("INVALID_REQUEST", "productRequired");
        }
        BatchJobType type = parseType(request.type(), BatchJobType.SET_DESIRED);
        String permission = type.targetPermission();
        Product product = productService.require(request.productKey());
        requireOtaConfigured(type);
        TargetScope scope = resolver.resolve(product, request.target());
        int count = resolver.count(product, scope, permission);
        List<Device> sample = count == 0 ? List.of() : resolver.sample(product, scope, PREVIEW_SAMPLE, permission);
        Map<String, Presence> online;
        try {
            online = presence.getAll(sample.stream().map(Device::getDeviceKey).toList());
        } catch (RuntimeException e) {
            log.warn("Presence unavailable for batch preview", e);
            online = null;
        }
        Map<String, Presence> state = online;
        return new PreviewView(count, sample.stream().map(d -> new DeviceBrief(d.getDeviceKey(), d.getName(),
                state == null ? null : state.containsKey(d.getDeviceKey()) && state.get(d.getDeviceKey()).online()))
                .toList());
    }

    /**
     * 创建并开始一个任务（spec 6.2）。校验顺序：字段格式 400 → 产品 404 →（UPGRADE_FIRMWARE）平台未配置下载地址
     * 503 OTA_NOT_CONFIGURED → 载荷按物模型预校验 400（保留 A1 / A2 的
     * 错误码，无码时为 INVALID_PAYLOAD；服务不存在为 400 SERVICE_NOT_FOUND）→ 圈选对象不在 batch.manage 范围 404 →
     * 0 台 400 NO_TARGET_DEVICES → 超过上限 400 TOO_MANY_TARGETS → 本租户活跃任务已达上限 409 TOO_MANY_ACTIVE_JOBS。
     * <p>通过后在一个事务中（先锁租户行，串行化同租户的并发创建以守住活跃任务上限）插入 RUNNING 任务与全部 PENDING
     * 设备记录（按 device_key 排序编 seq，分块批量插入）。执行身份为创建人；代入租户的平台管理员记 impersonated。
     *
     * @return 新任务视图
     */
    public BatchJobView create(AuthPrincipal actor, CreateBatchJobRequest request) {
        Params p = validate(request);
        Product product = productService.require(p.productKey());
        JsonNode payload = normalizePayload(p.type(), product.getProductKey(), request.payload());
        TargetScope scope = resolver.resolve(product, request.target());
        String permission = p.type().targetPermission();
        int count = resolver.count(product, scope, permission);
        if (count == 0) {
            throw ApiException.badRequest("NO_TARGET_DEVICES");
        }
        if (count > props.maxTargets()) {
            throw ApiException.badRequest("TOO_MANY_TARGETS", null, count, props.maxTargets());
        }
        List<Device> targets = resolver.devices(product, scope, permission);
        if (targets.isEmpty()) {
            throw ApiException.badRequest("NO_TARGET_DEVICES");
        }
        // 计数与取设备是两次查询，其间可能新增设备：按实际取到的台数再判一次上限
        if (targets.size() > props.maxTargets()) {
            throw ApiException.badRequest("TOO_MANY_TARGETS", null, targets.size(), props.maxTargets());
        }
        long tenant = TenantContext.require();
        OffsetDateTime now = now();
        BatchJob job = new BatchJob();
        job.setTenantId(tenant);
        job.setName(p.name());
        job.setType(p.type());
        job.setProductId(product.getId());
        job.setProductKey(product.getProductKey());
        job.setTarget(scope.snapshot());
        job.setScopeProjectId(scope.scopeProjectId());
        job.setScopeSiteId(scope.scopeSiteId());
        job.setPayload(payload);
        job.setRate(p.rate());
        job.setMaxInFlight(p.maxInFlight());
        job.setCanarySize(p.canarySize());
        job.setFailureThreshold(p.failureThreshold());
        job.setMinSamplesForThreshold(MIN_SAMPLES_FOR_THRESHOLD);
        job.setDeadline(now.plusHours(p.deadlineHours()));
        // 结果跟踪期 = 截止时间 + conduit.batch.tracking-grace（默认 10 分钟：指令最长超时 60 秒 + 清扫宽限 30 秒，留足余量；spec 4.1）
        job.setTrackingUntil(job.getDeadline().plus(props.trackingGrace()));
        job.setState(BatchJobState.RUNNING);
        job.setTotal(targets.size());
        job.setPendingCount(targets.size());
        job.setRunAsUserId(actor.userId());
        job.setImpersonated(actor.impersonating());
        job.setCreatedBy(actor.userId());
        job.setCreatedByName(actor.username());
        job.setCreatedAt(now);
        job.setStartedAt(now);
        job.setUpdatedAt(now);

        tx.executeWithoutResult(status -> {
            tenants.lockById(tenant);
            Long active = jobs.selectCount(new LambdaQueryWrapper<BatchJob>()
                    .in(BatchJob::getState, BatchJobState.RUNNING, BatchJobState.PAUSED));
            if (active != null && active >= props.maxActivePerTenant()) {
                throw ApiException.conflict("TOO_MANY_ACTIVE_JOBS", null, props.maxActivePerTenant());
            }
            jobs.insert(job);
            List<BatchJobItem> rows = new ArrayList<>(targets.size());
            int seq = 0;
            for (Device d : targets) {
                BatchJobItem item = new BatchJobItem();
                item.setJobId(job.getId());
                item.setTenantId(tenant);
                item.setDeviceId(d.getId());
                item.setDeviceKey(d.getDeviceKey());
                item.setSeq(++seq);
                rows.add(item);
            }
            for (int from = 0; from < rows.size(); from += BatchJobItemMapper.INSERT_CHUNK) {
                items.insertPending(rows.subList(from, Math.min(from + BatchJobItemMapper.INSERT_CHUNK, rows.size())));
            }
        });
        log.info("Batch job created: id={} tenant={} type={} productKey={} total={} user={} impersonated={}",
                job.getId(), tenant, p.type(), product.getProductKey(), targets.size(), actor.username(),
                actor.impersonating());
        return view(jobs.selectById(job.getId()), product.getName());
    }

    /**
     * 按物模型预校验并规范化载荷。SET_DESIRED：{@code {"desired":{…}}}，复用 A2 校验，不允许清除（值为 null）；
     * INVOKE_SERVICE：{@code {"service":"…","params":{…}}}，复用 A1 校验；
     * ROTATE_SECRET：载荷缺省或 {@code {}} 规范化为 {@code {}}，其他内容 400 INVALID_PAYLOAD；
     * UPGRADE_FIRMWARE：{@code {"packageId","timeoutMinutes"}} 严格读取（未知字段 400 UNKNOWN_FIELD、类型不符 400 INVALID_REQUEST），
     * 缺包 id 或有效期不在 5～1440 分钟 400 INVALID_PAYLOAD，包不存在或不属于该产品 400 PACKAGE_NOT_FOUND；规范化后两个字段
     * 都写入（有效期缺省 60）。校验错误一律 400，保留原错误码。
     *
     * @throws ApiException 503 OTA_NOT_CONFIGURED：UPGRADE_FIRMWARE 且平台未配置下载地址（先于载荷校验；不改写为 400）
     */
    JsonNode normalizePayload(BatchJobType type, String productKey, JsonNode payload) {
        requireOtaConfigured(type);
        try {
            ObjectNode out = json.createObjectNode();
            switch (type) {
                case SET_DESIRED -> {
                    Map<String, JsonNode> desired = shadows.validateDesired(productKey, payload.get("desired"));
                    List<String> clears = desired.entrySet().stream().filter(e -> e.getValue() == null)
                            .map(Map.Entry::getKey).toList();
                    if (!clears.isEmpty()) {
                        // 迁移前中文即以「, 」连接：作为一个原始参数传入
                        throw ApiException.badRequest("INVALID_PAYLOAD", "desiredClear", String.join(", ", clears));
                    }
                    ObjectNode values = out.putObject("desired");
                    desired.forEach(values::set);
                }
                case INVOKE_SERVICE -> {
                    JsonNode service = payload.get("service");
                    Map<String, Object> params = commands.validateParams(productKey,
                            service == null || !service.isTextual() ? null : service.asText(), payload.get("params"));
                    out.put("service", service.asText());
                    out.set("params", json.valueToTree(params));
                }
                case ROTATE_SECRET -> {
                    if (payload != null && !payload.isNull() && !(payload.isObject() && payload.isEmpty())) {
                        throw ApiException.badRequest("INVALID_PAYLOAD", "rotateNoPayload");
                    }
                }
                case UPGRADE_FIRMWARE -> {
                    UpgradePayload upgrade = BatchRequestReader.read(json, payload, UpgradePayload.class);
                    if (upgrade == null || upgrade.packageId() == null) {
                        throw ApiException.badRequest("INVALID_PAYLOAD", "packageRequired");
                    }
                    int minutes = upgrade.timeoutMinutes() == null ? OtaUpgradeService.DEFAULT_TIMEOUT_MINUTES
                            : upgrade.timeoutMinutes();
                    if (minutes < OtaUpgradeService.MIN_TIMEOUT_MINUTES || minutes > OtaUpgradeService.MAX_TIMEOUT_MINUTES) {
                        throw ApiException.badRequest("INVALID_PAYLOAD", "upgradeTimeout",
                                OtaUpgradeService.MIN_TIMEOUT_MINUTES, OtaUpgradeService.MAX_TIMEOUT_MINUTES);
                    }
                    Product product = productService.require(productKey);
                    if (packages.findForProduct(product.getId(), upgrade.packageId()).isEmpty()) {
                        throw ApiException.badRequest("PACKAGE_NOT_FOUND", "batch");
                    }
                    out.put("packageId", upgrade.packageId());
                    out.put("timeoutMinutes", minutes);
                }
            }
            return out;
        } catch (ApiException e) {
            // 保留原异常的目录键与参数（detail 仍按请求语言生成）；码只认基线已有的码（BatchJobRound.LEGACY_REASON_CODES），
            // 国际化 A 新补的码（INVALID_DESIRED、INVALID_PARAMS、SERVICE_REQUIRED、PRODUCT_NOT_FOUND 等）仍报 INVALID_PAYLOAD
            String code = BatchJobRound.legacyCode(e);
            throw ApiException.recode(e, HttpStatus.BAD_REQUEST, code == null ? "INVALID_PAYLOAD" : code);
        }
    }

    /**
     * UPGRADE_FIRMWARE 要求平台已配置固件下载地址：未配置时整个任务的每台设备都会失败，在创建 / 预览时就拒绝
     * （V0.4-C 终审修复），而不是逐台记失败。
     *
     * @throws ApiException 503 OTA_NOT_CONFIGURED
     */
    private void requireOtaConfigured(BatchJobType type) {
        if (type == BatchJobType.UPGRADE_FIRMWARE && !otaProps.downloadConfigured()) {
            throw ApiException.unavailable("OTA_NOT_CONFIGURED", "batch");
        }
    }

    /**
     * 分页列出调用者可见的任务，按 id 倒序。
     *
     * @param state      可选，按任务状态筛选；非法值 400
     * @param type       可选，按类型筛选；非法值 400
     * @param productKey 可选，按产品标识筛选
     */
    public PageView<BatchJobView> list(String state, String type, String productKey, int page, int size) {
        BatchJobState stateFilter = parse(BatchJobState.class, state,
                v -> ApiException.badRequest("INVALID_REQUEST", "jobStateFilter", v));
        BatchJobType typeFilter = parse(BatchJobType.class, type,
                v -> ApiException.badRequest("INVALID_REQUEST", "jobTypeFilter", v));
        LambdaQueryWrapper<BatchJob> q = new LambdaQueryWrapper<BatchJob>()
                .eq(stateFilter != null, BatchJob::getState, stateFilter)
                .eq(typeFilter != null, BatchJob::getType, typeFilter)
                .eq(productKey != null && !productKey.isBlank(), BatchJob::getProductKey, productKey)
                .orderByDesc(BatchJob::getId);
        AuthorizationContext.State auth = AuthorizationContext.current();
        if (auth != null && !auth.scope().tenantPermission(BatchAccess.READ)) {
            BatchAccess.Grants grants = BatchAccess.grants(auth.scope(), BatchAccess.READ);
            if (grants.empty()) {
                return new PageView<>(List.of(), 0, page, size);
            }
            q.and(w -> {
                if (!grants.projects().isEmpty()) {
                    w.in(BatchJob::getScopeProjectId, grants.projects());
                }
                if (!grants.projects().isEmpty() && !grants.sites().isEmpty()) {
                    w.or();
                }
                if (!grants.sites().isEmpty()) {
                    w.in(BatchJob::getScopeSiteId, grants.sites());
                }
            });
        }
        Page<BatchJob> result = jobs.selectPage(new Page<>(page, size), q);
        Map<Long, String> names = productNames(result.getRecords());
        Map<Long, String> versions = targetVersions(result.getRecords());
        return new PageView<>(result.getRecords().stream().map(j -> view(j, names.get(j.getProductId()), versions))
                .toList(), result.getTotal(), page, size);
    }

    /** 任务详情；不存在、其他租户或不在调用者 batch.read 范围内一律 404。 */
    public BatchJobView get(long id) {
        BatchJob job = requireVisible(id, BatchAccess.READ);
        return view(job, productNames(List.of(job)).get(job.getProductId()));
    }

    /**
     * 设备明细，按 seq 排序。只列调用者有 device.read 的设备：enforce 下非租户级 device.read 时只含其范围内的设备
     * （已删除的设备无法判断范围，不列出）；shadow 模式不按范围过滤。
     *
     * @param state 可选，按设备状态筛选；非法值 400
     */
    public PageView<BatchItemView> items(long id, String state, int page, int size) {
        BatchJob job = requireVisible(id, BatchAccess.READ);
        BatchItemState stateFilter = parse(BatchItemState.class, state,
                v -> ApiException.badRequest("INVALID_REQUEST", "itemStateFilter", v));
        LambdaQueryWrapper<BatchJobItem> q = new LambdaQueryWrapper<BatchJobItem>()
                .eq(BatchJobItem::getJobId, job.getId())
                .eq(stateFilter != null, BatchJobItem::getState, stateFilter)
                .orderByAsc(BatchJobItem::getSeq);
        AuthorizationContext.State auth = AuthorizationContext.current();
        if (auth != null && !auth.scope().tenantPermission(DEVICE_READ)) {
            // 谓词只含数据库读到的数字 id（见 AuthorizedScope.predicate），拼接安全
            String predicate = auth.scope().predicate("device", "azd", DEVICE_READ);
            q.inSql(BatchJobItem::getDeviceId, "select azd.id from device azd where azd.tenant_id = "
                    + auth.scope().tenant() + (predicate == null ? "" : " and (" + predicate + ")"));
        }
        return BatchAccess.withPermission(DEVICE_READ, () -> {
            Page<BatchJobItem> result = items.selectPage(new Page<>(page, size), q);
            List<Long> deviceIds = result.getRecords().stream().map(BatchJobItem::getDeviceId)
                    .filter(Objects::nonNull).distinct().toList();
            Map<Long, String> names = deviceIds.isEmpty() ? Map.of()
                    : devices.selectBatchIds(deviceIds).stream()
                    .collect(Collectors.toMap(Device::getId, d -> d.getName() == null ? "" : d.getName()));
            return new PageView<>(result.getRecords().stream().map(i -> itemView(i, names.get(i.getDeviceId())))
                    .toList(), result.getTotal(), page, size);
        });
    }

    /** 暂停：仅 RUNNING，否则 409 JOB_STATE_CONFLICT。 */
    public BatchJobView pause(AuthPrincipal actor, long id) {
        BatchJob job = requireVisible(id, BatchAccess.MANAGE);
        if (jobs.pause(job.getId(), now()) == 0) {
            throw ApiException.conflict("JOB_STATE_CONFLICT", "pause");
        }
        log.info("Batch job paused: id={} tenant={} user={}", job.getId(), job.getTenantId(), actor.username());
        return controlled(job.getId());
    }

    /**
     * 继续：仅 PAUSED，否则 409 JOB_STATE_CONFLICT；暂停原因为 PACKAGE_DELETED（固件包已删除）时 409 PACKAGE_DELETED：
     * 包不会再回来，继续只会立即再暂停，须取消后用新包重建（V0.4-C 终审修复）。执行身份改为继续者并记继续人；失败率基线
     * 设为当前计数，阈值只看此后新结束的设备。执行器以 {@code resumed_at} 非空判断已人工继续过（此后不再有灰度暂停）。
     * 条件 UPDATE 同时排除 PACKAGE_DELETED，0 行时按最新的任务行区分两种 409。
     */
    public BatchJobView resume(AuthPrincipal actor, long id) {
        BatchJob job = requireVisible(id, BatchAccess.MANAGE);
        if (jobs.resume(job.getId(), actor.userId(), actor.username(), actor.impersonating(), now()) == 0) {
            BatchJob current = jobs.selectById(job.getId());
            if (current != null && current.getState() == BatchJobState.PAUSED
                    && current.getPauseReason() == PauseReason.PACKAGE_DELETED) {
                throw ApiException.conflict("PACKAGE_DELETED");
            }
            throw ApiException.conflict("JOB_STATE_CONFLICT", "resume");
        }
        log.info("Batch job resumed: id={} tenant={} user={} previousReason={}", job.getId(), job.getTenantId(),
                actor.username(), job.getPauseReason());
        return controlled(job.getId());
    }

    /**
     * 取消：RUNNING / PAUSED，否则 409 JOB_STATE_CONFLICT。已下发的不撤回。
     * <ul>
     *   <li>没有存活执行者（租约为空或已到期）：本接口在同一事务中收尾——任务改 CANCELLED，未开始的设备记为
     *       SKIPPED(CANCELLED) 并按实际改动行数调整计数；RUNNING 设备保留，结果由之后认领的执行器继续推进；</li>
     *   <li>有存活执行者：只改状态，执行者下一轮（约 1 秒）读到后以同样的条件 UPDATE 收尾。</li>
     * </ul>
     * 两条路径都用「state = PENDING」条件改写设备记录，同一台设备只会被其中一方计入。
     */
    public BatchJobView cancel(AuthPrincipal actor, long id) {
        BatchJob job = requireVisible(id, BatchAccess.MANAGE);
        OffsetDateTime now = now();
        Integer skipped = tx.execute(status -> {
            if (jobs.cancelUnleased(job.getId(), now) == 1) {
                int n = items.skipPending(job.getId(), BatchJobItem.REASON_CANCELLED, now);
                if (n > 0) {
                    jobs.movePendingToSkipped(job.getId(), n, now);
                }
                return n;
            }
            if (jobs.cancel(job.getId(), now) == 1) {
                return -1;
            }
            return null;
        });
        if (skipped == null) {
            throw ApiException.conflict("JOB_STATE_CONFLICT", "cancel");
        }
        log.info("Batch job cancelled: id={} tenant={} user={} finalizedBy={} skipped={}", job.getId(),
                job.getTenantId(), actor.username(), skipped < 0 ? "executor" : "api", Math.max(skipped, 0));
        return controlled(job.getId());
    }

    /**
     * 控制操作（暂停 / 继续 / 取消）成功后的响应：重新读取任务并组装视图，不再检查 batch.read。
     * 调用者已在任务范围上通过 batch.manage 检查（spec 6.5：控制要 batch.manage 即可见），只有 batch.manage 的自定义角色
     * 也拿到生效后的任务视图，而不是「操作已生效却返回 404」。
     */
    private BatchJobView controlled(long id) {
        BatchJob job = jobs.selectById(id);
        if (job == null) {
            throw jobNotFound(id);
        }
        return view(job, productNames(List.of(job)).get(job.getProductId()));
    }

    /** 取当前租户的任务并检查调用者在任务范围上持有给定权限；否则 404（不泄露任务是否存在）。 */
    private BatchJob requireVisible(long id, String permission) {
        BatchJob job = jobs.selectById(id);
        if (job == null || !BatchAccess.allows(permission, job.getScopeProjectId(), job.getScopeSiteId())) {
            throw jobNotFound(id);
        }
        return job;
    }

    /** 批量任务不存在与范围外共用的 404（不泄露任务是否存在）。 */
    private static ApiException jobNotFound(long id) {
        return ApiException.notFound("BATCH_JOB_NOT_FOUND", null, id);
    }

    /** 解析筛选枚举；空白为 null，非法值抛 {@code unknown} 给出的 400（「未知的任务状态: X」等）。 */
    private static <E extends Enum<E>> E parse(Class<E> type, String value,
                                               java.util.function.Function<String, ApiException> unknown) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return Arrays.stream(type.getEnumConstants()).filter(e -> e.name().equals(value)).findFirst()
                .orElseThrow(() -> unknown.apply(value));
    }

    private Map<Long, String> productNames(List<BatchJob> list) {
        List<Long> ids = list.stream().map(BatchJob::getProductId).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        return products.selectBatchIds(ids).stream().collect(Collectors.toMap(Product::getId,
                pr -> pr.getName() == null ? "" : pr.getName(), (a, b) -> a));
    }

    private BatchJobView view(BatchJob j, String productName) {
        return view(j, productName, targetVersions(List.of(j)));
    }

    /**
     * 一批任务中 UPGRADE_FIRMWARE 的目标版本（一次查询）：包 id → 版本，已删除的包不在结果中。
     */
    private Map<Long, String> targetVersions(List<BatchJob> list) {
        List<Long> ids = list.stream().map(BatchJobService::packageId).filter(Objects::nonNull).distinct().toList();
        return ids.isEmpty() ? Map.of() : packages.versions(ids);
    }

    /** UPGRADE_FIRMWARE 载荷中的包 id；其他类型为 null。 */
    static Long packageId(BatchJob j) {
        if (j.getType() == null) {
            return null;
        }
        return switch (j.getType()) {
            case UPGRADE_FIRMWARE -> j.getPayload() != null && j.getPayload().path("packageId").canConvertToLong()
                    ? j.getPayload().path("packageId").asLong() : null;
            case SET_DESIRED, INVOKE_SERVICE, ROTATE_SECRET -> null;
        };
    }

    private BatchJobView view(BatchJob j, String productName, Map<Long, String> versions) {
        Long packageId = packageId(j);
        Set<String> permissions = AuthorizationContext.current() == null ? null
                : batchPermissions(AuthorizationContext.permissions(j.getScopeProjectId(), j.getScopeSiteId()));
        // 只在灰度暂停时统计「等上线」台数，避免列表每行多一次查询
        int waitingOnline = j.getState() == BatchJobState.PAUSED && j.getPauseReason() == PauseReason.CANARY
                ? items.countWaitingOnline(j.getId()) : 0;
        return new BatchJobView(j.getId(), j.getName(), name(j.getType()), j.getProductKey(), productName,
                j.getTarget(), j.getPayload(), j.getRate(), j.getMaxInFlight(), j.getCanarySize(),
                j.getFailureThreshold(), j.getMinSamplesForThreshold(), j.getDeadline(), j.getTrackingUntil(),
                name(j.getState()), name(j.getPauseReason()),
                new Counts(j.getTotal(), j.getPendingCount(), j.getRunningCount(), j.getSucceededCount(),
                        j.getFailedCount(), j.getSkippedCount(), j.getUnknownCount()),
                j.getCreatedByName(), Boolean.TRUE.equals(j.getImpersonated()), j.getResumedByName(),
                j.getResumedAt(), j.getCreatedAt(), j.getStartedAt(), j.getFinishedAt(), waitingOnline,
                ThresholdSample.of(j), permissions, packageId == null ? null : versions.get(packageId));
    }

    private static Set<String> batchPermissions(Set<String> all) {
        return all == null ? Set.of() : all.stream().filter(p -> p.startsWith("batch."))
                .collect(Collectors.toUnmodifiableSet());
    }

    private static BatchItemView itemView(BatchJobItem i, String deviceName) {
        return new BatchItemView(i.getSeq(), i.getDeviceKey(), deviceName, i.getDeviceId() == null, name(i.getState()),
                i.getReason(), i.getDetail(), i.getRefId(), i.getAttempts() == null ? 0 : i.getAttempts(),
                Boolean.TRUE.equals(i.getWaitingOnline()), i.getNextAttemptAt(), i.getStartedAt(), i.getFinishedAt());
    }

    private static String name(Enum<?> e) {
        return e == null ? null : e.name();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }
}
