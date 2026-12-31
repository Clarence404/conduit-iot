package dev.conduit.server.command;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchContext;
import dev.conduit.server.batch.BatchLeaseFence;
import dev.conduit.server.command.CommandDtos.CommandView;
import dev.conduit.server.command.CommandDtos.IssueCommandRequest;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.device.gateway.DownlinkRoute;
import dev.conduit.server.device.gateway.DownlinkRouter;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.thingmodel.ServiceDefinition;
import dev.conduit.server.thingmodel.ServiceDefinitionMapper;
import dev.conduit.server.thingmodel.ServiceDefinitionService;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 设备指令的下发与查询（V0.4-A1 spec 6.1、7.1）。
 * <p>设备一律经 {@link DeviceService#require} 取得（租户与项目 / 站点范围过滤），再按 device_id 读写指令，
 * 范围外或其他租户的设备统一 404。状态转换、回执处理与超时清扫不在本类。
 * <p>事务与下行流：记录在 {@link TransactionTemplate} 事务内插入，{@code execute} 正常返回即表示已提交，
 * 之后才写下行流。不用注册 {@code TransactionSynchronization.afterCommit}，因为那里抛出的异常会被事务管理器
 * 吞掉或包装，接口无法据此返回 503；在 {@code execute} 之后同步写流，HTTP 响应就能如实反映写流结果。
 * 事务回滚（含提交失败）时不会写流。
 * <p>批量任务经 {@link #issueForBatch} 复用同一流程（V0.4-A3），只是可重试 / 不确定的情形以返回值表达。
 */
@Service
public class CommandService {

    private static final Logger log = LoggerFactory.getLogger(CommandService.class);

    /** 下行 topic 后缀，transport 拼为 {@code conduit/{pk}/{dk}/down/service}。 */
    static final String SERVICE_TOPIC = "down/service";

    private final DeviceService devices;
    private final DeviceMapper deviceMapper;
    private final ProductMapper products;
    private final ServiceDefinitionService serviceDefinitions;
    private final ServiceDefinitionMapper serviceMapper;
    private final PresenceStore presence;
    private final DeviceCommandMapper commands;
    private final DownlinkBus downlink;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;
    private final CommandProperties props;
    private final BatchLeaseFence fence;
    private final DownlinkRouter router;

    public CommandService(DeviceService devices, DeviceMapper deviceMapper, ProductMapper products,
                          ServiceDefinitionService serviceDefinitions, ServiceDefinitionMapper serviceMapper,
                          PresenceStore presence, DeviceCommandMapper commands, DownlinkBus downlink,
                          TransactionTemplate tx, ObjectMapper json, Clock clock, CommandProperties props,
                          BatchLeaseFence fence, DownlinkRouter router) {
        this.devices = devices;
        this.deviceMapper = deviceMapper;
        this.products = products;
        this.serviceDefinitions = serviceDefinitions;
        this.serviceMapper = serviceMapper;
        this.presence = presence;
        this.commands = commands;
        this.downlink = downlink;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
        this.props = props;
        this.fence = fence;
        this.router = router;
    }

    /**
     * 向一台设备下发指令。
     * <p>顺序：取设备（范围外 404）→ 已退役 409 DEVICE_RETIRED → 停用 409 DEVICE_DISABLED → 不在线（无在线记录或 online=false，
     * 不论来源）409 DEVICE_OFFLINE
     * → 服务不存在 404 SERVICE_NOT_FOUND → 参数不合格 400 → 事务内锁设备行、数未结束（PENDING / SENT）指令，
     * 达到上限 409 TOO_MANY_PENDING，否则插入 PENDING 记录 → 提交后写下行流。前面任一步失败都不建记录。
     * <p>写下行流抛异常时无法确定是否已写入（如客户端超时但 Redis 已执行）：记录保持 PENDING（由超时清扫处理），
     * 记 WARN 并抛 503 COMMAND_DISPATCH_UNCERTAIN。每条已建记录的指令记一行 INFO（id、设备、服务、操作人，不记参数）。
     * <p>路由（V0.4-D spec 8）：在线状态的来源为网关时，下行条目带网关的完整 topic {@code down/sub/service}，报文末尾加子设备
     * {@code deviceKey}；直连在线时条目与报文与之前逐字节相同。指令记录与发送报告仍属于子设备。
     *
     * @param actor 发起人；用户名与是否代入租户写入记录快照
     * @return PENDING 状态的指令记录
     */
    public CommandView issue(AuthPrincipal actor, String deviceKey, IssueCommandRequest request) {
        Attempt a = attempt(actor, actor.username(), null, deviceKey, request);
        return switch (a.outcome().kind()) {
            case ISSUED -> CommandView.of(a.row(), a.serviceName(), json);
            case OFFLINE -> throw ApiException.conflict("DEVICE_OFFLINE", "command");
            case TOO_MANY_PENDING -> throw ApiException.conflict("TOO_MANY_PENDING", null,
                    props.maxPendingPerDevice());
            case DISPATCH_UNCERTAIN -> throw ApiException.unavailable("COMMAND_DISPATCH_UNCERTAIN");
        };
    }

    /**
     * 批量任务下发一条指令（V0.4-A3 spec 4.3、7）。与 {@link #issue} 走同一套检查与事务，区别只在：
     * <ul>
     *   <li>不在线、未结束指令已满、写流结果不确定以返回值表达（见 {@link IssueOutcome}），不抛异常；
     *       不确定时带出已建的指令 id，执行器据此继续跟踪；</li>
     *   <li>记录写 {@code batch_job_id}，操作人快照为 {@link BatchContext#operatorLabel()}「用户名（批量 #id）」；</li>
     *   <li>{@code ctx} 带租约 owner 时，插入记录的事务先经 {@link BatchLeaseFence} 锁任务行确认租约，失效则回滚并抛
     *       {@link dev.conduit.server.batch.BatchLeaseLostException}（不建记录、不写下行流）。</li>
     * </ul>
     * 设备不存在 / 范围外（404）、停用（409 DEVICE_DISABLED）、服务不存在（404）、参数不合格（400）仍抛 {@link ApiException}。
     * <p>在调用方已设置的租户与 {@code AuthorizationContext} 下执行，本方法不解析身份；设备仍经 {@link DeviceService#require}
     * 做范围检查。
     */
    public IssueOutcome issueForBatch(BatchContext ctx, String deviceKey, IssueCommandRequest request) {
        return attempt(ctx.actor(), ctx.operatorLabel(), ctx, deviceKey, request).outcome();
    }

    /**
     * 按产品物模型预校验服务与参数，不读写任何设备（V0.4-A3 批量任务创建时用，spec 6.2 第 3 步）。
     *
     * @return 规范化后的参数（与单设备下发写入记录的参数一致）
     * @throws ApiException 400 SERVICE_REQUIRED 服务标识为空；404 SERVICE_NOT_FOUND 服务不存在；400 INVALID_PARAMS 参数不合格（列出全部问题）
     */
    public Map<String, Object> validateParams(String productKey, String service, JsonNode params) {
        if (service == null || service.isBlank()) {
            throw ApiException.badRequest("SERVICE_REQUIRED");
        }
        ServiceDefinition def = serviceDefinitions.find(productKey, service)
                .orElseThrow(() -> serviceNotFound(service));
        return CommandParamValidator.validate(def.getInputParams(), params);
    }

    /**
     * 单设备与批量下发的共用流程：检查、事务内锁设备行并插入记录、提交后写下行流。可重试与不确定的情形以
     * {@link IssueOutcome} 返回，校验错误抛 {@link ApiException}。
     *
     * @param operatorName 写入 created_by_name 的操作人快照
     * @param batch        批量上下文；单设备下发为 null。带租约 owner 时，插入记录的事务先经租约栅栏锁任务行
     * @throws dev.conduit.server.batch.BatchLeaseLostException 批量调用时租约已失效（未建记录）
     */
    private Attempt attempt(AuthPrincipal actor, String operatorName, BatchContext batch, String deviceKey,
                            IssueCommandRequest request) {
        Long batchJobId = batch == null ? null : batch.batchJobId();
        Device device = devices.require(deviceKey);
        if (request == null || request.service() == null || request.service().isBlank()) {
            throw ApiException.badRequest("SERVICE_REQUIRED");
        }
        if (Device.RETIRED.equals(device.getStatus())) {
            throw ApiException.conflict("DEVICE_RETIRED", "command");
        }
        if (!Device.ENABLED.equals(device.getStatus())) {
            throw ApiException.conflict("DEVICE_DISABLED", "command");
        }
        // 「只对在线设备下发」取设备自己的在线状态，不论来源（直连或经网关）
        Optional<Presence> state = presence.get(device.getDeviceKey());
        if (!state.map(Presence::online).orElse(false)) {
            return new Attempt(IssueOutcome.of(IssueOutcome.Kind.OFFLINE), null, null);
        }
        if (state.get().connectionless()) {
            throw ApiException.conflict("DEVICE_HTTP_ONLY");
        }
        String productKey = productKey(device);
        ServiceDefinition def = serviceDefinitions.find(productKey, request.service())
                .orElseThrow(() -> serviceNotFound(request.service()));
        Map<String, Object> params = CommandParamValidator.validate(def.getInputParams(), request.params());
        // 路由在下发时刻按在线来源确定（V0.4-D spec 8），放在服务与参数校验之后（400 / 404 不触发网关身份回源）：
        // 经网关在线且绑定复核通过（同租户、设备行的 gateway_device_id 等于该网关）的子设备走网关的 down/sub/service
        DownlinkRoute route = router.forPresence(state, device.getDeviceKey(), device.getTenantId(),
                device.getGatewayDeviceId());

        // 截到毫秒：协议里的 ts / expiresAt 是毫秒，库里的 created_at / expires_at 与之严格一致
        Instant createdAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Instant expiresAt = createdAt.plusSeconds(def.getTimeoutSeconds());
        DeviceCommand row = newRow(actor, operatorName, batchJobId, device, productKey, def.getIdentifier(), params,
                createdAt, expiresAt);
        String payload = route.payload(payload(row.getId(), def.getIdentifier(), params, createdAt, expiresAt),
                device.getDeviceKey(), json);

        Boolean inserted = tx.execute(status -> {
            // 批量调用：先锁任务行确认租约仍属于本执行者（锁顺序 任务行 → 设备行），失效则回滚、不建记录
            fence.hold(batch);
            // 锁设备行后再计数：并发下发同一设备时串行，不会同时越过上限
            // 锁不到（require 之后设备被删除，或在 enforce 下被移出操作者范围）：按设备不存在处理，不建记录
            if (deviceMapper.lockById(device.getId()) == null) {
                throw ApiException.notFound("DEVICE_NOT_FOUND", "named", device.getDeviceKey());
            }
            Long pending = commands.selectCount(new LambdaQueryWrapper<DeviceCommand>()
                    .eq(DeviceCommand::getDeviceId, device.getId())
                    .in(DeviceCommand::getStatus, DeviceCommand.PENDING, DeviceCommand.SENT));
            if (pending != null && pending >= props.maxPendingPerDevice()) {
                return false;
            }
            commands.insert(row);
            return true;
        });
        if (!Boolean.TRUE.equals(inserted)) {
            return new Attempt(IssueOutcome.of(IssueOutcome.Kind.TOO_MANY_PENDING), null, null);
        }
        if (batchJobId == null) {
            log.info("Command issued: id={} deviceKey={} service={} user={}", row.getId(), device.getDeviceKey(),
                    def.getIdentifier(), operatorName);
        } else {
            log.info("Command issued: id={} deviceKey={} service={} user={} batchJobId={}", row.getId(),
                    device.getDeviceKey(), def.getIdentifier(), actor.username(), batchJobId);
        }

        try {
            downlink.publish(new DownlinkCommand(row.getId(), productKey, device.getDeviceKey(), SERVICE_TOPIC,
                    payload, expiresAt.toEpochMilli(), DownlinkCommand.Kind.COMMAND, route.topic(SERVICE_TOPIC)));
        } catch (RuntimeException e) {
            log.warn("Command dispatch uncertain, left PENDING: id={} deviceKey={}", row.getId(),
                    device.getDeviceKey(), e);
            return new Attempt(IssueOutcome.uncertain(row.getId()), row, def.getName());
        }
        return new Attempt(IssueOutcome.issued(row.getId()), row, def.getName());
    }

    /** 服务不存在 404 SERVICE_NOT_FOUND，与服务定义接口同码同文（「服务不存在: 标识」）。 */
    private static ApiException serviceNotFound(String service) {
        return ApiException.notFound("SERVICE_NOT_FOUND", "named", service);
    }

    /** 共用流程的内部结果：对外结果、已建记录（未建为 null）与服务名称（供单设备视图）。 */
    private record Attempt(IssueOutcome outcome, DeviceCommand row, String serviceName) {
    }

    /**
     * 分页列出设备的指令，按创建时间倒序（同一时刻按 id 倒序）。
     *
     * @param status 可选，按状态过滤；不是合法状态返回 400
     */
    public PageView<CommandView> list(String deviceKey, String status, int page, int size) {
        String filter = status == null || status.isBlank() ? null : status;
        if (filter != null && !DeviceCommand.STATUSES.contains(filter)) {
            throw ApiException.badRequest("INVALID_REQUEST", "commandStatus", status);
        }
        Device device = devices.require(deviceKey);
        LambdaQueryWrapper<DeviceCommand> query = new LambdaQueryWrapper<DeviceCommand>()
                .eq(DeviceCommand::getDeviceId, device.getId())
                .eq(filter != null, DeviceCommand::getStatus, filter)
                .orderByDesc(DeviceCommand::getCreatedAt)
                .orderByDesc(DeviceCommand::getId);
        Page<DeviceCommand> result = commands.selectPage(new Page<>(page, size), query);
        Map<String, String> names = serviceNames(device.getProductId());
        List<CommandView> items = result.getRecords().stream()
                .map(c -> CommandView.of(c, names.get(c.getService()), json)).toList();
        return new PageView<>(items, result.getTotal(), page, size);
    }

    /** 取设备的一条指令；指令不存在或不属于该设备（含范围外设备）一律 404。 */
    public CommandView get(String deviceKey, String id) {
        Device device = devices.require(deviceKey);
        DeviceCommand c = commands.selectOne(new LambdaQueryWrapper<DeviceCommand>()
                .eq(DeviceCommand::getId, id).eq(DeviceCommand::getDeviceId, device.getId()));
        if (c == null) {
            throw ApiException.notFound("COMMAND_NOT_FOUND", null, id);
        }
        return CommandView.of(c, serviceNames(device.getProductId()).get(c.getService()), json);
    }

    private String productKey(Device device) {
        Product product = products.selectById(device.getProductId());
        if (product == null) {
            throw ApiException.notFound("PRODUCT_NOT_FOUND");
        }
        return product.getProductKey();
    }

    /** 产品当前全部服务的标识到名称映射；已删除的服务不在其中（视图中 serviceName 为 null）。 */
    private Map<String, String> serviceNames(long productId) {
        List<ServiceDefinition> defs = serviceMapper.selectList(new LambdaQueryWrapper<ServiceDefinition>()
                .eq(ServiceDefinition::getProductId, productId));
        return defs == null ? Map.of() : defs.stream().filter(d -> d.getName() != null)
                .collect(Collectors.toMap(ServiceDefinition::getIdentifier, ServiceDefinition::getName, (a, b) -> a));
    }

    private DeviceCommand newRow(AuthPrincipal actor, String operatorName, Long batchJobId, Device device,
                                 String productKey, String service, Map<String, Object> params, Instant createdAt,
                                 Instant expiresAt) {
        DeviceCommand row = new DeviceCommand();
        row.setId(CommandIds.next());
        row.setTenantId(device.getTenantId());
        row.setDeviceId(device.getId());
        row.setDeviceKey(device.getDeviceKey());
        row.setProductKey(productKey);
        row.setService(service);
        row.setParams(json.valueToTree(params));
        row.setStatus(DeviceCommand.PENDING);
        row.setCreatedBy(actor.userId());
        row.setCreatedByName(operatorName);
        row.setBatchJobId(batchJobId);
        row.setImpersonated(actor.impersonating());
        row.setCreatedAt(OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));
        row.setExpiresAt(OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
        row.setLateReply(false);
        return row;
    }

    /** 下发报文（spec 4.1）：字段顺序固定为 id、service、params、ts、expiresAt。 */
    private String payload(String id, String service, Map<String, Object> params, Instant ts, Instant expiresAt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("service", service);
        body.put("params", params);
        body.put("ts", ts.toEpochMilli());
        body.put("expiresAt", expiresAt.toEpochMilli());
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize command payload", e);
        }
    }
}
