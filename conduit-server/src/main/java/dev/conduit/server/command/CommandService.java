package dev.conduit.server.command;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.command.CommandDtos.CommandView;
import dev.conduit.server.command.CommandDtos.IssueCommandRequest;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.DeviceService;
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
import org.springframework.http.HttpStatus;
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
import java.util.stream.Collectors;

/**
 * 设备指令的下发与查询（V0.4-A1 spec 6.1、7.1）。
 * <p>设备一律经 {@link DeviceService#require} 取得（租户与项目 / 站点范围过滤），再按 device_id 读写指令，
 * 范围外或其他租户的设备统一 404。状态转换、回执处理与超时清扫不在本类。
 * <p>事务与下行流：记录在 {@link TransactionTemplate} 事务内插入，{@code execute} 正常返回即表示已提交，
 * 之后才写下行流。不用注册 {@code TransactionSynchronization.afterCommit}，因为那里抛出的异常会被事务管理器
 * 吞掉或包装，接口无法据此返回 503；在 {@code execute} 之后同步写流，HTTP 响应就能如实反映写流结果。
 * 事务回滚（含提交失败）时不会写流。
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

    public CommandService(DeviceService devices, DeviceMapper deviceMapper, ProductMapper products,
                          ServiceDefinitionService serviceDefinitions, ServiceDefinitionMapper serviceMapper,
                          PresenceStore presence, DeviceCommandMapper commands, DownlinkBus downlink,
                          TransactionTemplate tx, ObjectMapper json, Clock clock, CommandProperties props) {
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
    }

    /**
     * 向一台设备下发指令。
     * <p>顺序：取设备（范围外 404）→ 停用 409 DEVICE_DISABLED → 不在线（无在线记录或 online=false）409 DEVICE_OFFLINE
     * → 服务不存在 404 SERVICE_NOT_FOUND → 参数不合格 400 → 事务内锁设备行、数未结束（PENDING / SENT）指令，
     * 达到上限 409 TOO_MANY_PENDING，否则插入 PENDING 记录 → 提交后写下行流。前面任一步失败都不建记录。
     * <p>写下行流抛异常时无法确定是否已写入（如客户端超时但 Redis 已执行）：记录保持 PENDING（由超时清扫处理），
     * 记 WARN 并抛 503 COMMAND_DISPATCH_UNCERTAIN。每条已建记录的指令记一行 INFO（id、设备、服务、操作人，不记参数）。
     *
     * @param actor 发起人；用户名与是否代入租户写入记录快照
     * @return PENDING 状态的指令记录
     */
    public CommandView issue(AuthPrincipal actor, String deviceKey, IssueCommandRequest request) {
        Device device = devices.require(deviceKey);
        if (request == null || request.service() == null || request.service().isBlank()) {
            throw ApiException.badRequest("服务标识不能为空");
        }
        if (!Device.ENABLED.equals(device.getStatus())) {
            throw new ApiException(HttpStatus.CONFLICT, "设备已停用，不能下发指令", "DEVICE_DISABLED");
        }
        if (!presence.get(device.getDeviceKey()).map(Presence::online).orElse(false)) {
            throw new ApiException(HttpStatus.CONFLICT, "设备不在线，不能下发指令", "DEVICE_OFFLINE");
        }
        String productKey = productKey(device);
        ServiceDefinition def = serviceDefinitions.find(productKey, request.service())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "服务不存在: " + request.service(),
                        "SERVICE_NOT_FOUND"));
        Map<String, Object> params = CommandParamValidator.validate(def.getInputParams(), request.params());

        // 截到毫秒：协议里的 ts / expiresAt 是毫秒，库里的 created_at / expires_at 与之严格一致
        Instant createdAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Instant expiresAt = createdAt.plusSeconds(def.getTimeoutSeconds());
        DeviceCommand row = newRow(actor, device, productKey, def.getIdentifier(), params, createdAt, expiresAt);
        String payload = payload(row.getId(), def.getIdentifier(), params, createdAt, expiresAt);

        tx.execute(status -> {
            // 锁设备行后再计数：并发下发同一设备时串行，不会同时越过上限
            // 锁不到（require 之后设备被删除，或在 enforce 下被移出操作者范围）：按设备不存在处理，不建记录
            if (deviceMapper.lockById(device.getId()) == null) {
                throw ApiException.notFound("设备不存在: " + device.getDeviceKey());
            }
            Long pending = commands.selectCount(new LambdaQueryWrapper<DeviceCommand>()
                    .eq(DeviceCommand::getDeviceId, device.getId())
                    .in(DeviceCommand::getStatus, DeviceCommand.PENDING, DeviceCommand.SENT));
            if (pending != null && pending >= props.maxPendingPerDevice()) {
                throw new ApiException(HttpStatus.CONFLICT,
                        "该设备未结束的指令已达 " + props.maxPendingPerDevice() + " 条，请等待完成后再下发", "TOO_MANY_PENDING");
            }
            commands.insert(row);
            return null;
        });
        log.info("Command issued: id={} deviceKey={} service={} user={}", row.getId(), device.getDeviceKey(),
                def.getIdentifier(), actor.username());

        try {
            downlink.publish(new DownlinkCommand(row.getId(), productKey, device.getDeviceKey(), SERVICE_TOPIC,
                    payload, expiresAt.toEpochMilli()));
        } catch (RuntimeException e) {
            log.warn("Command dispatch uncertain, left PENDING: id={} deviceKey={}", row.getId(),
                    device.getDeviceKey(), e);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "下发结果未知，请查看指令记录",
                    "COMMAND_DISPATCH_UNCERTAIN");
        }
        return CommandView.of(row, def.getName(), json);
    }

    /**
     * 分页列出设备的指令，按创建时间倒序（同一时刻按 id 倒序）。
     *
     * @param status 可选，按状态过滤；不是合法状态返回 400
     */
    public PageView<CommandView> list(String deviceKey, String status, int page, int size) {
        String filter = status == null || status.isBlank() ? null : status;
        if (filter != null && !DeviceCommand.STATUSES.contains(filter)) {
            throw ApiException.badRequest("未知的指令状态: " + status);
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
            throw ApiException.notFound("指令不存在: " + id);
        }
        return CommandView.of(c, serviceNames(device.getProductId()).get(c.getService()), json);
    }

    private String productKey(Device device) {
        Product product = products.selectById(device.getProductId());
        if (product == null) {
            throw ApiException.notFound("产品不存在");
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

    private DeviceCommand newRow(AuthPrincipal actor, Device device, String productKey, String service,
                                 Map<String, Object> params, Instant createdAt, Instant expiresAt) {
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
        row.setCreatedByName(actor.username());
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
