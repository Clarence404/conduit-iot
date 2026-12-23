package dev.conduit.server.report;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AppUserMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.dashboard.DashboardDtos.ScopeRequest;
import dev.conduit.server.dashboard.DashboardDtos.ScopeView;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.notification.ReportMailChannel;
import dev.conduit.server.organization.Project;
import dev.conduit.server.organization.ProjectMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.report.ReportCalendar.Period;
import dev.conduit.server.report.ReportCalendar.Rule;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import dev.conduit.server.report.ReportDtos.CreateReportRequest;
import dev.conduit.server.report.ReportDtos.LastRun;
import dev.conduit.server.report.ReportDtos.Permissions;
import dev.conduit.server.report.ReportDtos.RecipientCandidate;
import dev.conduit.server.report.ReportDtos.RunPage;
import dev.conduit.server.report.ReportDtos.RunView;
import dev.conduit.server.report.ReportDtos.ScheduleView;
import dev.conduit.server.report.ReportDtos.UpdateReportRequest;
import dev.conduit.server.report.ReportDtos.UserRef;
import dev.conduit.server.report.ReportParams.TelemetryParams;
import dev.conduit.server.report.ReportScheduleRecipientMapper.RecipientRow;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.ProductProperty;
import dev.conduit.server.thingmodel.ProductPropertyMapper;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 报表计划的增删改查、启停与立即运行（V0.6-C spec 4、6.1、7.1、8、9.1、9.2）。
 *
 * <p><b>校验顺序</b>（创建 / 修改）：请求体严格读取 400 {@code UNKNOWN_FIELD}（顶层、{@code scope} 由控制器读取，{@code params}
 * 按类型在这里检查）→ 字段 400（{@code INVALID_REQUEST} 带 {@code path}、{@code INVALID_TIMEZONE}、{@code INVALID_EMAIL}、
 * {@code TOO_MANY_RECIPIENTS}）→ 范围对象 404 {@code SCOPE_NOT_FOUND}（不存在或无 {@code report.manage} + 数据权限，不区分）
 * → 参数 400 {@code INVALID_REPORT_PARAMS}（产品与设备按调用者 {@code telemetry.history.read} 查询）→ 收件人 400
 * {@code RECIPIENT_NOT_FOUND} → 版本 409 → 名称 409 → 数量 409（每租户 50 个，先锁租户行再计数）。修改时计划本身先按旧范围
 * 上的管理权取出（不满足 404），新范围另须满足，因此改范围要求新旧两端都可管。
 *
 * <p><b>负责人</b>：创建、修改、启用时改为操作人（代入时为平台管理员，{@code owner_impersonated = true}），报表以负责人的
 * 权限生成。
 *
 * <p><b>修改与启用先补入队</b>（spec 4.2）：同一事务内先锁计划行，旧 {@code next_run_at} 已到期（调度器还没扫到）时按
 * <b>修改前</b>的定义经 {@link ReportRunMapper#insertScheduledRun} 入队该周期（{@code on conflict do nothing}），再按新值
 * 重算 {@code next_run_at}，避免在到期与扫描之间修改计划吞掉一次运行。时刻一律取数据库 {@code now()}。
 *
 * <p>创建、修改、删除、启用、停用、立即运行各记一行 INFO（计划 id、名称、类型、操作人），不记参数、收件人与邮箱。
 */
@Service
public class ReportScheduleService {

    private static final Logger log = LoggerFactory.getLogger(ReportScheduleService.class);

    /** 每租户计划上限。 */
    static final int MAX_PER_TENANT = 50;
    /** 名称最大字符数（按码点）。 */
    static final int MAX_NAME = 64;
    /** 说明最大字符数。 */
    static final int MAX_DESCRIPTION = 256;
    /** 用户收件人上限。 */
    static final int MAX_RECIPIENTS = 20;
    /** 另填邮箱上限。 */
    static final int MAX_EMAILS = 10;
    /** 邮箱最大长度。 */
    static final int MAX_EMAIL_LENGTH = 254;
    /** 候选人：SQL 先取的用户数上限。 */
    static final int CANDIDATE_SCAN = 1000;
    /** 候选人：返回数上限。 */
    static final int CANDIDATE_LIMIT = 50;

    private static final Pattern EMAIL = Pattern.compile("^[^\\s@,;<>]+@[^\\s@,;<>]+\\.[^\\s@,;<>]+$");
    private static final Pattern SEND_TIME = Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");
    private static final String SCOPE_TENANT = ReportDefinition.SCOPE_TENANT;
    private static final String SCOPE_PROJECT = ReportDefinition.SCOPE_PROJECT;
    private static final String SCOPE_SITE = ReportDefinition.SCOPE_SITE;
    private static final String TRIGGER_MANUAL = "MANUAL";

    private final ReportScheduleMapper schedules;
    private final ReportRunMapper runs;
    private final ReportScheduleRecipientMapper recipients;
    private final ReportAccess access;
    private final ProjectMapper projects;
    private final SiteMapper sites;
    private final ProductMapper products;
    private final ProductPropertyMapper properties;
    private final DeviceMapper devices;
    private final AppUserMapper users;
    private final AuthorizationService authorization;
    private final ReportScheduler scheduler;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final ObjectProvider<ReportMailChannel> channels;

    public ReportScheduleService(ReportScheduleMapper schedules, ReportRunMapper runs,
                                 ReportScheduleRecipientMapper recipients, ReportAccess access, ProjectMapper projects,
                                 SiteMapper sites, ProductMapper products, ProductPropertyMapper properties,
                                 DeviceMapper devices, AppUserMapper users, AuthorizationService authorization,
                                 ReportScheduler scheduler, ObjectMapper json, TransactionTemplate tx,
                                 ObjectProvider<ReportMailChannel> channels) {
        this.schedules = schedules;
        this.runs = runs;
        this.recipients = recipients;
        this.access = access;
        this.projects = projects;
        this.sites = sites;
        this.products = products;
        this.properties = properties;
        this.devices = devices;
        this.users = users;
        this.authorization = authorization;
        this.scheduler = scheduler;
        this.json = json;
        this.tx = tx;
        this.channels = channels;
    }

    /** 字段校验后的计划内容（范围已规范化，时区已解析）。 */
    record Fields(String name, String description, ReportType type, ScopeRequest scope, ReportFrequency frequency,
                  Integer weekday, LocalTime sendTime, ZoneId zone, List<String> recipients, List<String> extraEmails) {

        Rule rule() {
            return new Rule(frequency, weekday, sendTime, zone);
        }
    }

    /** 解析后的范围：存库的两列（至多一个非空）与快照用的编码、名称。 */
    record Target(Long projectId, Long siteId, String code, String name) {
        static final Target TENANT = new Target(null, null, null, null);
    }

    // ------------------------------------------------------------------ 查询

    /**
     * 分页列出调用者可见的计划（{@code report.read} 范围），按更新时间倒序。
     *
     * @param keyword 名称包含（{@code %}、{@code _}、{@code \} 按字面）
     * @param type    类型筛选，可空
     * @param enabled 启用状态筛选，可空
     * @throws ApiException 400 {@code INVALID_REQUEST}（类型不认识）
     */
    public PageView<ScheduleView> list(String keyword, String type, Boolean enabled, int page, int size) {
        ReportType t = type == null || type.isBlank() ? null : parseType(type);
        LambdaQueryWrapper<ReportSchedule> q = new LambdaQueryWrapper<ReportSchedule>()
                .like(keyword != null && !keyword.isBlank(), ReportSchedule::getName,
                        keyword == null ? null : likeLiteral(keyword.strip()))
                .eq(t != null, ReportSchedule::getType, t)
                .eq(enabled != null, ReportSchedule::getEnabled, enabled)
                .orderByDesc(ReportSchedule::getUpdatedAt).orderByDesc(ReportSchedule::getId);
        if (!access.restrictList(q)) {
            return new PageView<>(List.of(), 0, page, size);
        }
        IPage<ReportSchedule> result = schedules.selectPage(new Page<>(page, size), q);
        return new PageView<>(views(result.getRecords()), result.getTotal(), page, size);
    }

    /** 详情；不存在或不在调用者 {@code report.read} 范围内 404。 */
    public ScheduleView get(long id) {
        return views(List.of(requireVisible(id))).get(0);
    }

    /**
     * 运行记录分页，按创建时刻倒序；只要 {@code report.read}。{@code channelConfigured} 为邮件通道是否已配置
     * （存在 {@link ReportMailChannel} Bean）。
     */
    public RunPage runs(long id, int page, int size) {
        ReportSchedule s = requireVisible(id);
        IPage<ReportRun> result = runs.selectPage(new Page<>(page, size), new LambdaQueryWrapper<ReportRun>()
                .select(ReportRun.class, f -> !f.getColumn().equals("summary"))
                .eq(ReportRun::getScheduleId, id)
                .orderByDesc(ReportRun::getCreatedAt).orderByDesc(ReportRun::getId));
        // 逐行按运行快照的范围判断（计划范围改窄后，旧运行对窄范围用户不可下载）
        return new RunPage(result.getRecords().stream()
                .map(r -> runView(r, access.canDownloadRun(s, r.getDefinition()))).toList(), result.getTotal(),
                page, size, channelConfigured());
    }

    /**
     * 收件人候选（spec 7.1）：在该范围上持有该类型数据权限的本租户启用用户，按用户名排序，最多 50 个。
     * 调用者须在该范围上持有 {@code report.manage} 与数据权限，否则（或范围对象不存在）404 {@code SCOPE_NOT_FOUND}。
     *
     * @param scopeType TENANT（缺省）/ PROJECT / SITE
     * @param scopeCode 项目或站点编码
     * @param keyword   用户名或显示名包含
     */
    public List<RecipientCandidate> recipients(String type, String scopeType, String scopeCode, String keyword) {
        ReportType t = parseType(type);
        String st = scopeType == null || scopeType.isBlank() ? SCOPE_TENANT : scopeType;
        String code = scopeCode == null || scopeCode.isBlank() ? null : scopeCode.strip();
        ScopeRequest scope = switch (st) {
            case SCOPE_TENANT -> new ScopeRequest(SCOPE_TENANT, null, null);
            case SCOPE_PROJECT -> new ScopeRequest(SCOPE_PROJECT, requireCode(code), null);
            case SCOPE_SITE -> new ScopeRequest(SCOPE_SITE, null, requireCode(code));
            default -> throw invalid("scopeType", "范围类型只能是 TENANT、PROJECT 或 SITE");
        };
        Target target = resolveScope(scope, t);
        Long projectId = target.siteId() != null ? access.projectOf(target.siteId()) : target.projectId();
        String k = keyword == null || keyword.isBlank() ? null : likeLiteral(keyword.strip());
        List<AppUser> candidates = users.selectList(new LambdaQueryWrapper<AppUser>()
                .eq(AppUser::getTenantId, TenantContext.require())
                .eq(AppUser::getStatus, AppUser.ACTIVE)
                .and(k != null, w -> w.like(AppUser::getUsername, k).or().like(AppUser::getDisplayName, k))
                .orderByAsc(AppUser::getUsername)
                .last("limit " + CANDIDATE_SCAN));
        // 与发送时过滤同一判断（spec 7.2，ReportRecipients）：每个请求一个 UserScopes
        AuthorizationService.UserScopes scopes = authorization.userScopes();
        List<RecipientCandidate> out = new ArrayList<>();
        for (AppUser u : candidates) {
            if (out.size() >= CANDIDATE_LIMIT) {
                break;
            }
            if (!scopes.allowedAtScope(u, t.dataPermission(), projectId, target.siteId())) {
                continue;
            }
            out.add(new RecipientCandidate(u.getUsername(), u.getDisplayName(),
                    u.getEmail() != null && !u.getEmail().isBlank()));
        }
        return out;
    }

    // ------------------------------------------------------------------ 写

    /**
     * 创建（201）。启用时按数据库当前时刻算出下次运行时刻；负责人为操作人。
     *
     * @throws ApiException 400 / 404 {@code SCOPE_NOT_FOUND} / 409 {@code REPORT_NAME_EXISTS} / {@code TOO_MANY_SCHEDULES}
     */
    public ScheduleView create(AuthPrincipal actor, CreateReportRequest r) {
        if (r == null) {
            throw invalid("body", "请求体不能为空");
        }
        ReportType type = parseType(r.type());
        ReportRequestReader.checkParamFields(type, r.params());
        Fields f = fields(r.name(), r.description(), type, r.scope(), r.frequency(), r.weekday(), r.sendTime(),
                r.timezone(), r.recipients(), r.extraEmails());
        Target target = resolveScope(f.scope(), type);
        ReportParams params = params(type, r.params(), target);
        List<Long> userIds = recipientIds(f.recipients());
        boolean enabled = r.enabled() == null || r.enabled();
        long tenant = TenantContext.require();

        ReportSchedule s = new ReportSchedule();
        s.setTenantId(tenant);
        apply(s, f, target, params);
        s.setEnabled(enabled);
        s.setOwnerUserId(actor.userId());
        s.setOwnerImpersonated(actor.impersonating());
        s.setOwnerName(actor.username());
        s.setVersion(1);
        s.setCreatedByName(actor.username());
        s.setUpdatedByName(actor.username());
        try {
            tx.executeWithoutResult(status -> {
                schedules.lockTenant(tenant);
                if (schedules.exists(new LambdaQueryWrapper<ReportSchedule>().eq(ReportSchedule::getName, f.name()))) {
                    throw nameExists();
                }
                if (schedules.countAll() >= MAX_PER_TENANT) {
                    throw ApiException.legacy(HttpStatus.CONFLICT, "本租户的报表计划已达 " + MAX_PER_TENANT + " 个",
                            "TOO_MANY_SCHEDULES");
                }
                if (enabled) {
                    s.setNextRunAt(odt(ReportCalendar.nextTriggerAfter(f.rule(), schedules.dbNow())));
                }
                schedules.insert(s);
                if (!userIds.isEmpty()) {
                    recipients.insertAll(tenant, s.getId(), userIds);
                }
            });
        } catch (DuplicateKeyException e) {
            throw translateDuplicate(e);
        }
        log.info("Report schedule created: id={} name={} type={} operator={}", s.getId(), s.getName(), type,
                actor.username());
        return views(List.of(schedules.selectById(s.getId()))).get(0);
    }

    /**
     * 修改（整体替换），版本加一；负责人改为操作人。旧 {@code next_run_at} 已到期时先按修改前的定义补入队，再按新值重算。
     *
     * @throws ApiException 400；404 计划不可管或 {@code SCOPE_NOT_FOUND}；409 版本冲突（带 {@code version} 与
     *                      {@code updatedByName}）或重名
     */
    public ScheduleView update(AuthPrincipal actor, long id, UpdateReportRequest r) {
        if (r == null) {
            throw invalid("body", "请求体不能为空");
        }
        ReportType type = parseType(r.type());
        ReportRequestReader.checkParamFields(type, r.params());
        if (r.scope() == null) {
            throw invalid("scope", "修改报表计划必须给出范围；全租户请写 {\"type\":\"TENANT\"}");
        }
        Fields f = fields(r.name(), r.description(), type, r.scope(), r.frequency(), r.weekday(), r.sendTime(),
                r.timezone(), r.recipients(), r.extraEmails());
        if (r.expectedVersion() == null) {
            throw invalid("expectedVersion", "expectedVersion 不能为空");
        }
        ReportSchedule old = requireManageable(id);
        if (old.getType() != type) {
            throw invalid("type", "报表类型创建后不能修改");
        }
        Target target = resolveScope(f.scope(), type);
        ReportParams params = params(type, r.params(), target);
        List<Long> userIds = recipientIds(f.recipients());
        int[] backfilled = {0};
        try {
            tx.executeWithoutResult(status -> {
                ReportSchedule cur = schedules.lockById(id);
                if (cur == null || !access.canManage(cur)) {
                    throw notFound(id);
                }
                if (!Objects.equals(cur.getVersion(), r.expectedVersion())) {
                    throw versionConflict(cur);
                }
                if (schedules.exists(new LambdaQueryWrapper<ReportSchedule>().eq(ReportSchedule::getName, f.name())
                        .ne(ReportSchedule::getId, id))) {
                    throw nameExists();
                }
                Instant now = schedules.dbNow();
                backfilled[0] = backfill(cur, now);
                boolean enabled = r.enabled() == null ? Boolean.TRUE.equals(cur.getEnabled()) : r.enabled();
                ReportSchedule s = new ReportSchedule();
                s.setId(id);
                apply(s, f, target, params);
                s.setEnabled(enabled);
                // 编辑保存后负责人改为保存者、范围已重新解析：因负责人或范围失效的自动停用原因随之作废（立即运行据此放行）
                String reason = cur.getDisabledReason();
                s.setDisabledReason(enabled || (reason != null && AUTO_DISABLED_BLOCKING_RUN.contains(reason)) ? null
                        : reason);
                s.setNextRunAt(enabled ? odt(ReportCalendar.nextTriggerAfter(f.rule(), now)) : null);
                s.setOwnerUserId(actor.userId());
                s.setOwnerImpersonated(actor.impersonating());
                s.setOwnerName(actor.username());
                s.setUpdatedByName(actor.username());
                if (schedules.updateAll(s, r.expectedVersion()) == 0) {
                    throw versionConflict(cur);
                }
                recipients.deleteBySchedule(id);
                if (!userIds.isEmpty()) {
                    recipients.insertAll(cur.getTenantId(), id, userIds);
                }
            });
        } catch (DuplicateKeyException e) {
            throw translateDuplicate(e);
        }
        log.info("Report schedule updated: id={} name={} type={} backfilled={} operator={}", id, f.name(), type,
                backfilled[0], actor.username());
        return views(List.of(schedules.selectById(id))).get(0);
    }

    /** 删除（级联删除全部运行记录与文件、收件人）；不可管 404。 */
    public void delete(AuthPrincipal actor, long id) {
        ReportSchedule s = requireManageable(id);
        if (schedules.deleteById(id) == 0) {
            throw notFound(id);
        }
        log.info("Report schedule deleted: id={} name={} type={} operator={}", id, s.getName(), s.getType(),
                actor.username());
    }

    /**
     * 启用：负责人改为操作人、清除停用原因、按现在重算下次运行时刻（已启用时同样执行，到期的先补入队）。
     *
     * @throws ApiException 400 {@code INVALID_REQUEST}（库中的定时规则无法解析，须先编辑）
     */
    public ScheduleView enable(AuthPrincipal actor, long id) {
        requireManageable(id);
        ReportSchedule[] locked = new ReportSchedule[1];
        tx.executeWithoutResult(status -> {
            ReportSchedule cur = schedules.lockById(id);
            if (cur == null || !access.canManage(cur)) {
                throw notFound(id);
            }
            Rule rule;
            try {
                rule = ReportCalendar.rule(cur);
            } catch (DateTimeException | IllegalArgumentException | NullPointerException e) {
                throw invalid("timezone", "定时规则无效，请编辑后启用");
            }
            Instant now = schedules.dbNow();
            backfill(cur, now);
            schedules.enable(id, ReportCalendar.nextTriggerAfter(rule, now), actor.userId(), actor.impersonating(),
                    actor.username(), actor.username());
            locked[0] = cur;
        });
        log.info("Report schedule enabled: id={} name={} type={} operator={}", id, locked[0].getName(),
                locked[0].getType(), actor.username());
        return views(List.of(schedules.selectById(id))).get(0);
    }

    /** 人工停用：下次运行时刻与停用原因置空，负责人不变；不补入队。 */
    public ScheduleView disable(AuthPrincipal actor, long id) {
        ReportSchedule s = requireManageable(id);
        if (schedules.disable(id, actor.username()) == 0) {
            throw notFound(id);
        }
        log.info("Report schedule disabled: id={} name={} type={} operator={}", id, s.getName(), s.getType(),
                actor.username());
        return views(List.of(schedules.selectById(id))).get(0);
    }

    /** 自动停用原因中，负责人不变时「立即运行」必然再次跳过的几种。 */
    private static final Set<String> AUTO_DISABLED_BLOCKING_RUN = Set.of(ReportSchedule.DISABLED_OWNER_DISABLED,
            ReportSchedule.DISABLED_OWNER_NO_ACCESS, ReportSchedule.DISABLED_SCOPE_NOT_FOUND);

    /**
     * 立即运行（spec 4.3，202）：以现在为参照取最近一个完整周期，插入手动运行（不占定时位），然后唤醒执行线程。
     * 人工停用的计划也可立即运行；因负责人或范围失效自动停用的不行（见下）。
     *
     * @throws ApiException 409 {@code REPORT_OWNER_MISSING}（没有负责人）、409 {@code REPORT_SCHEDULE_DISABLED}（已因负责人
     *                      停用 / 失权或范围不存在被自动停用：负责人不变时结果必然再次跳过，最终审查修复）、409
     *                      {@code REPORT_RUN_IN_PROGRESS}（已有 PENDING / GENERATING 的手动运行）
     */
    public RunView runNow(AuthPrincipal actor, long id) {
        ReportSchedule s = requireManageable(id);
        if (s.getOwnerUserId() == null) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "计划没有负责人，请先启用或编辑保存", "REPORT_OWNER_MISSING");
        }
        if (!Boolean.TRUE.equals(s.getEnabled()) && s.getDisabledReason() != null
                && AUTO_DISABLED_BLOCKING_RUN.contains(s.getDisabledReason())) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "计划已因负责人或范围失效停用，请编辑保存或重新启用",
                    "REPORT_SCHEDULE_DISABLED");
        }
        Rule rule;
        try {
            rule = ReportCalendar.rule(s);
        } catch (DateTimeException | IllegalArgumentException | NullPointerException e) {
            throw invalid("timezone", "定时规则无效，请编辑后再运行");
        }
        Period period = ReportCalendar.periodFor(rule, schedules.dbNow());
        ReportRun run = new ReportRun();
        run.setTenantId(s.getTenantId());
        run.setScheduleId(id);
        run.setTrigger(TRIGGER_MANUAL);
        run.setTriggeredByName(actor.username());
        run.setPeriodStart(odt(period.start()));
        run.setPeriodEnd(odt(period.end()));
        run.setPeriodLabel(period.label());
        run.setDefinition(ReportDefinition.of(s, snapshot(s)).toJson(json));
        run.setState(RunState.PENDING);
        try {
            runs.insert(run);
        } catch (DuplicateKeyException e) {
            if (String.valueOf(e.getMessage()).contains("uk_report_run_manual_active")) {
                throw ApiException.legacy(HttpStatus.CONFLICT, "该计划已有正在生成的手动运行", "REPORT_RUN_IN_PROGRESS");
            }
            throw e;
        }
        scheduler.wake();
        log.info("Report run requested: run={} schedule={} name={} type={} operator={}", run.getId(), id, s.getName(),
                s.getType(), actor.username());
        ReportRun created = runs.selectById(run.getId());
        return runView(created, access.canDownloadRun(s, created.getDefinition()));
    }

    // ------------------------------------------------------------------ 校验

    /** 第 2 步：字段格式。 */
    static Fields fields(String name, String description, ReportType type, ScopeRequest scope, String frequency,
                         Integer weekday, String sendTime, String timezone, List<String> recipients,
                         List<String> extraEmails) {
        String n = name(name);
        String desc = description == null || description.isBlank() ? null : description.strip();
        if (desc != null && desc.codePointCount(0, desc.length()) > MAX_DESCRIPTION) {
            throw invalid("description", "说明不能超过 " + MAX_DESCRIPTION + " 个字符");
        }
        ReportFrequency freq;
        try {
            freq = ReportFrequency.valueOf(frequency == null ? "" : frequency);
        } catch (IllegalArgumentException e) {
            throw invalid("frequency", "频率只能是 DAILY、WEEKLY、MONTHLY");
        }
        if (freq == ReportFrequency.WEEKLY) {
            if (weekday == null || weekday < 1 || weekday > 7) {
                throw invalid("weekday", "周报须指定星期 1～7（1 = 周一）");
            }
        } else if (weekday != null) {
            throw invalid("weekday", "只有周报可以指定星期");
        }
        if (sendTime == null || !SEND_TIME.matcher(sendTime).matches()) {
            throw invalid("sendTime", "发送时刻格式为 HH:mm");
        }
        LocalTime time = LocalTime.parse(sendTime, HH_MM);
        ZoneId zone = ReportZones.parse(timezone);
        List<String> mails = emails(extraEmails);
        List<String> users = usernames(recipients);
        return new Fields(n, desc, type, scope(scope), freq, weekday, time, zone, users, mails);
    }

    private static String name(String raw) {
        String n = raw == null ? "" : raw.strip();
        int length = n.codePointCount(0, n.length());
        if (length < 1 || length > MAX_NAME) {
            throw invalid("name", "报表名称须为 1～" + MAX_NAME + " 个字符");
        }
        if (n.codePoints().anyMatch(ReportScheduleService::isControl)) {
            throw invalid("name", "报表名称不能含控制字符");
        }
        return n;
    }

    /** 控制字符与 Unicode 行 / 段分隔符（名称会进入邮件主题，同告警邮件的头部注入防护）。 */
    private static boolean isControl(int cp) {
        int t = Character.getType(cp);
        return t == Character.CONTROL || t == Character.LINE_SEPARATOR || t == Character.PARAGRAPH_SEPARATOR;
    }

    /** 范围必填：{@code {"type":"TENANT"}}、{@code {"projectCode"}} 或 {@code {"siteCode"}}（同仪表盘请求形状）。 */
    private static ScopeRequest scope(ScopeRequest scope) {
        if (scope == null) {
            throw invalid("scope", "必须给出范围；全租户请写 {\"type\":\"TENANT\"}");
        }
        String type = scope.type();
        String projectCode = blankToNull(scope.projectCode());
        String siteCode = blankToNull(scope.siteCode());
        if (projectCode != null && siteCode != null) {
            throw invalid("scope", "范围只能是项目或站点之一");
        }
        if (type == null) {
            if (projectCode != null) {
                return new ScopeRequest(SCOPE_PROJECT, projectCode, null);
            }
            if (siteCode != null) {
                return new ScopeRequest(SCOPE_SITE, null, siteCode);
            }
            throw invalid("scope", "必须给出范围；全租户请写 {\"type\":\"TENANT\"}");
        }
        boolean consistent = switch (type) {
            case SCOPE_TENANT -> projectCode == null && siteCode == null;
            case SCOPE_PROJECT -> projectCode != null;
            case SCOPE_SITE -> siteCode != null;
            default -> throw invalid("scope.type", "范围类型只能是 TENANT、PROJECT 或 SITE");
        };
        if (!consistent) {
            throw invalid("scope", "范围类型与编码不一致");
        }
        return new ScopeRequest(type, projectCode, siteCode);
    }

    /** 另填邮箱：去空白与大小写重复；个数 ≤ 10、长度 ≤ 254、格式合法，否则 400 {@code INVALID_EMAIL}。 */
    private static List<String> emails(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        if (raw.size() > MAX_EMAILS) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "另填邮箱最多 " + MAX_EMAILS + " 个", "INVALID_EMAIL");
        }
        Map<String, String> unique = new LinkedHashMap<>();
        for (String e : raw) {
            String v = e == null ? "" : e.strip();
            if (v.isEmpty() || v.length() > MAX_EMAIL_LENGTH || !EMAIL.matcher(v).matches()) {
                throw ApiException.legacy(HttpStatus.BAD_REQUEST, "邮箱格式不正确", "INVALID_EMAIL");
            }
            unique.putIfAbsent(v.toLowerCase(Locale.ROOT), v);
        }
        return List.copyOf(unique.values());
    }

    /** 用户收件人：0～20 个（400 {@code TOO_MANY_RECIPIENTS}），去重，不能为空白。 */
    private static List<String> usernames(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        if (raw.size() > MAX_RECIPIENTS) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "收件人最多 " + MAX_RECIPIENTS + " 个", "TOO_MANY_RECIPIENTS");
        }
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < raw.size(); i++) {
            String u = raw.get(i);
            if (u == null || u.isBlank()) {
                throw invalid("recipients[" + i + "]", "收件人不能为空");
            }
            out.add(u.strip());
        }
        return List.copyOf(out);
    }

    /**
     * 第 3 步：解析范围。编码在 {@code report.manage} 上下文中查询，查到后再判断范围上的 {@code report.manage} 与类型的数据权限
     * （project 表的 SQL 谓词会放行「含授权站点的项目」，只靠拦截器会让站点管理员建出项目级计划）。不存在与无权不区分，
     * 一律 404 {@code SCOPE_NOT_FOUND}。全租户须租户级持有。
     */
    private Target resolveScope(ScopeRequest scope, ReportType type) {
        String data = type.dataPermission();
        if (scope.projectCode() != null) {
            Project p = ScopeAccess.withPermission(ReportAccess.MANAGE, () -> projects.selectOne(
                    new LambdaQueryWrapper<Project>().eq(Project::getCode, scope.projectCode())));
            if (p == null || !access.allows(p.getId(), null, ReportAccess.MANAGE)
                    || !access.allows(p.getId(), null, data)) {
                throw scopeNotFound();
            }
            return new Target(p.getId(), null, p.getCode(), p.getName());
        }
        if (scope.siteCode() != null) {
            Site s = ScopeAccess.withPermission(ReportAccess.MANAGE, () -> sites.selectOne(
                    new LambdaQueryWrapper<Site>().eq(Site::getCode, scope.siteCode())));
            if (s == null || !ScopeAccess.allows(ReportAccess.MANAGE, s.getProjectId(), s.getId())
                    || !ScopeAccess.allows(data, s.getProjectId(), s.getId())) {
                throw scopeNotFound();
            }
            return new Target(null, s.getId(), s.getCode(), s.getName());
        }
        if (!ScopeAccess.allows(ReportAccess.MANAGE, null, null) || !ScopeAccess.allows(data, null, null)) {
            throw scopeNotFound();
        }
        return Target.TENANT;
    }

    /**
     * 第 4 步：类型参数。遥测另查库：产品按 Key 查；设备在调用者 {@code telemetry.history.read} 上下文中查（SQL 范围拦截器
     * 限定为调用者可见的设备），须属于该产品并在计划范围内；测点须在物模型中且不是 TEXT。查不到同样报
     * {@code INVALID_REPORT_PARAMS}（带 {@code path}）。
     */
    private ReportParams params(ReportType type, JsonNode raw, Target target) {
        ReportParams params = ReportRequestReader.params(json, type, raw);
        if (params instanceof TelemetryParams t) {
            checkTelemetry(t, target);
        }
        return params;
    }

    private void checkTelemetry(TelemetryParams t, Target target) {
        String perm = ReportType.TELEMETRY.dataPermission();
        Product product = ScopeAccess.withPermission(perm, () -> products.selectOne(
                new LambdaQueryWrapper<Product>().eq(Product::getProductKey, t.productKey())));
        if (product == null) {
            throw ReportRequestReader.invalid("params.productKey", "产品不存在");
        }
        List<Device> found = ScopeAccess.withPermission(perm, () -> devices.selectList(new LambdaQueryWrapper<Device>()
                .in(Device::getDeviceKey, t.deviceKeys())));
        Map<String, Device> byKey = found.stream().collect(Collectors.toMap(Device::getDeviceKey, Function.identity()));
        Map<Long, Long> siteProject = target.projectId() == null ? Map.of() : siteProjects(found);
        for (int i = 0; i < t.deviceKeys().size(); i++) {
            Device d = byKey.get(t.deviceKeys().get(i));
            boolean ok = d != null && product.getId().equals(d.getProductId())
                    && (target.siteId() == null || target.siteId().equals(d.getSiteId()))
                    && (target.projectId() == null || target.projectId().equals(siteProject.get(d.getSiteId())));
            if (!ok) {
                throw ReportRequestReader.invalid("params.deviceKeys[" + i + "]",
                        "设备不存在、不属于该产品或不在报表范围内: " + t.deviceKeys().get(i));
            }
        }
        Map<String, ProductProperty> model = properties.selectList(new LambdaQueryWrapper<ProductProperty>()
                        .eq(ProductProperty::getProductId, product.getId())
                        .in(ProductProperty::getIdentifier, t.properties()))
                .stream().collect(Collectors.toMap(ProductProperty::getIdentifier, Function.identity()));
        for (int i = 0; i < t.properties().size(); i++) {
            ProductProperty p = model.get(t.properties().get(i));
            if (p == null || p.getDataType() == DataType.TEXT) {
                throw ReportRequestReader.invalid("params.properties[" + i + "]",
                        "测点不在物模型中或为文本类型: " + t.properties().get(i));
            }
        }
    }

    /** 设备所在站点 → 所属项目（不按调用者范围过滤，只用于判断）。 */
    private Map<Long, Long> siteProjects(List<Device> found) {
        List<Long> siteIds = found.stream().map(Device::getSiteId).filter(Objects::nonNull).distinct().toList();
        if (siteIds.isEmpty()) {
            return Map.of();
        }
        return AuthorizationContext.unscoped(() -> sites.selectBatchIds(siteIds)).stream()
                .collect(Collectors.toMap(Site::getId, Site::getProjectId));
    }

    /**
     * 第 5 步：收件人用户名 → 用户 id。只认本租户启用的用户（平台管理员没有租户，同样不认）；
     * 第一个不满足的 400 {@code RECIPIENT_NOT_FOUND}，带 {@code username}。
     */
    private List<Long> recipientIds(List<String> usernames) {
        if (usernames.isEmpty()) {
            return List.of();
        }
        Map<String, Long> found = users.selectList(new LambdaQueryWrapper<AppUser>()
                        .select(AppUser::getId, AppUser::getUsername)
                        .eq(AppUser::getTenantId, TenantContext.require())
                        .eq(AppUser::getStatus, AppUser.ACTIVE)
                        .in(AppUser::getUsername, usernames))
                .stream().collect(Collectors.toMap(AppUser::getUsername, AppUser::getId));
        List<Long> ids = new ArrayList<>();
        for (String u : usernames) {
            Long id = found.get(u);
            if (id == null) {
                throw ApiException.legacy(HttpStatus.BAD_REQUEST, "收件人不存在或已停用: " + u, "RECIPIENT_NOT_FOUND")
                        .with("username", u);
            }
            ids.add(id);
        }
        return ids;
    }

    // ------------------------------------------------------------------ 内部

    /** 把校验后的字段写到实体（不含启用、负责人、版本与操作人）。 */
    private void apply(ReportSchedule s, Fields f, Target target, ReportParams params) {
        s.setScopeProjectId(target.projectId());
        s.setScopeSiteId(target.siteId());
        s.setName(f.name());
        s.setDescription(f.description());
        s.setType(f.type());
        s.setParams(params.toJson(json));
        s.setFrequency(f.frequency());
        s.setWeekday(f.weekday());
        s.setSendTime(f.sendTime());
        s.setTimezone(f.zone().getId());
        s.setExtraEmails(f.extraEmails());
    }

    /**
     * 补入队（spec 4.2）：锁住的计划仍启用且 {@code next_run_at} ≤ now 时，按修改前的规则取最近一个触发时刻的周期，
     * 以修改前的定义快照插入定时运行（{@code on conflict do nothing}）。租户取锁住的行自身的 tenant_id。
     * 旧规则已无法解析（数据被直接改坏）时不补。
     *
     * @return 插入条数（0 或 1）
     */
    private int backfill(ReportSchedule cur, Instant now) {
        if (!Boolean.TRUE.equals(cur.getEnabled()) || cur.getNextRunAt() == null
                || cur.getNextRunAt().toInstant().isAfter(now)) {
            return 0;
        }
        Rule rule;
        try {
            rule = ReportCalendar.rule(cur);
        } catch (DateTimeException | IllegalArgumentException | NullPointerException e) {
            return 0;
        }
        Period p = ReportCalendar.periodFor(rule, ReportCalendar.lastTriggerAtOrBefore(rule, now));
        ReportRun run = new ReportRun();
        run.setTenantId(cur.getTenantId());
        run.setScheduleId(cur.getId());
        run.setPeriodStart(odt(p.start()));
        run.setPeriodEnd(odt(p.end()));
        run.setPeriodLabel(p.label());
        run.setDefinition(ReportDefinition.of(cur, snapshot(cur)).toJson(json));
        return runs.insertScheduledRun(run);
    }

    /** 计划当前的范围快照（编码与名称不按调用者范围过滤：只写入运行定义）。 */
    private ScopeSnapshot snapshot(ReportSchedule s) {
        if (s.getScopeSiteId() != null) {
            Site site = AuthorizationContext.unscoped(() -> sites.selectById(s.getScopeSiteId()));
            return new ScopeSnapshot(SCOPE_SITE, s.getScopeSiteId(), site == null ? null : site.getCode(),
                    site == null ? null : site.getName());
        }
        if (s.getScopeProjectId() != null) {
            Project p = AuthorizationContext.unscoped(() -> projects.selectById(s.getScopeProjectId()));
            return new ScopeSnapshot(SCOPE_PROJECT, s.getScopeProjectId(), p == null ? null : p.getCode(),
                    p == null ? null : p.getName());
        }
        return ScopeSnapshot.tenant();
    }

    private ReportSchedule requireVisible(long id) {
        ReportSchedule s = schedules.selectById(id);
        if (s == null || !access.allows(s, ReportAccess.READ)) {
            throw notFound(id);
        }
        return s;
    }

    private ReportSchedule requireManageable(long id) {
        ReportSchedule s = schedules.selectById(id);
        if (s == null || !access.canManage(s)) {
            throw notFound(id);
        }
        return s;
    }

    /** 邮件通道是否已配置：容器中存在 {@link ReportMailChannel} Bean（与发送认领的条件一致）。 */
    private boolean channelConfigured() {
        return channels.orderedStream().findFirst().isPresent();
    }

    /** 一组计划的视图：范围、收件人、最近一次运行各一次查询。 */
    private List<ScheduleView> views(List<ReportSchedule> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> ids = rows.stream().map(ReportSchedule::getId).toList();
        List<Long> projectIds = rows.stream().map(ReportSchedule::getScopeProjectId).filter(Objects::nonNull).distinct().toList();
        List<Long> siteIds = rows.stream().map(ReportSchedule::getScopeSiteId).filter(Objects::nonNull).distinct().toList();
        Map<Long, Project> ps = projectIds.isEmpty() ? Map.of() : AuthorizationContext.unscoped(
                () -> projects.selectBatchIds(projectIds)).stream().collect(Collectors.toMap(Project::getId, Function.identity()));
        Map<Long, Site> ss = siteIds.isEmpty() ? Map.of() : AuthorizationContext.unscoped(
                () -> sites.selectBatchIds(siteIds)).stream().collect(Collectors.toMap(Site::getId, Function.identity()));
        Map<Long, List<UserRef>> recips = new LinkedHashMap<>();
        for (RecipientRow r : recipients.selectBySchedules(ids)) {
            recips.computeIfAbsent(r.getScheduleId(), k -> new ArrayList<>())
                    .add(new UserRef(r.getUsername(), r.getDisplayName()));
        }
        Map<Long, LastRun> last = runs.selectLatestBySchedules(ids).stream().collect(Collectors.toMap(
                ReportRun::getScheduleId,
                r -> new LastRun(r.getId(), r.getState(), r.getReason(), r.getPeriodLabel(), r.getCreatedAt())));
        return rows.stream().map(s -> {
            ScopeView scope;
            if (s.getScopeSiteId() != null) {
                Site site = ss.get(s.getScopeSiteId());
                scope = new ScopeView(SCOPE_SITE, site == null ? null : site.getCode(), site == null ? null : site.getName());
            } else if (s.getScopeProjectId() != null) {
                Project p = ps.get(s.getScopeProjectId());
                scope = new ScopeView(SCOPE_PROJECT, p == null ? null : p.getCode(), p == null ? null : p.getName());
            } else {
                scope = new ScopeView(SCOPE_TENANT, null, null);
            }
            return new ScheduleView(s.getId(), s.getName(), s.getDescription(), s.getType(), s.getParams(), scope,
                    s.getFrequency(), s.getWeekday(), s.getSendTime() == null ? null : HH_MM.format(s.getSendTime()),
                    s.getTimezone(), recips.getOrDefault(s.getId(), List.of()),
                    s.getExtraEmails() == null ? List.of() : s.getExtraEmails(), Boolean.TRUE.equals(s.getEnabled()),
                    s.getDisabledReason(), s.getNextRunAt(), s.getOwnerName(), last.get(s.getId()),
                    s.getVersion() == null ? 0 : s.getVersion(), s.getCreatedByName(), s.getUpdatedByName(),
                    s.getCreatedAt(), s.getUpdatedAt(), new Permissions(access.canManage(s), access.canDownload(s)));
        }).toList();
    }

    /**
     * 有可下载文件：已生成（{@code generated_at} 非空）且不是超限，任何状态都算——含发送重试耗尽的
     * {@code FAILED(SEND_ERROR)} 与过期未发的 {@code SKIPPED}（最终审查修复：内容仍在库中，用户收不到邮件时还能下载）。
     */
    private static RunView runView(ReportRun r, boolean download) {
        boolean hasFile = r.getGeneratedAt() != null && r.getReason() != RunReason.TOO_LARGE;
        return new RunView(r.getId(), r.getTrigger(), r.getTriggeredByName(), r.getPeriodStart(), r.getPeriodEnd(),
                r.getPeriodLabel(), r.getState(), r.getReason(), r.getAttempts() == null ? 0 : r.getAttempts(),
                r.getLastError(), r.getRowCount(), r.getSizeBytes(), r.getRecipientCount(), r.getCreatedAt(),
                r.getGeneratedAt(), r.getSentAt(), download && hasFile);
    }

    private static ReportType parseType(String type) {
        try {
            return ReportType.valueOf(type == null ? "" : type);
        } catch (IllegalArgumentException e) {
            throw invalid("type", "报表类型只能是 ALARM_SUMMARY、DEVICE_STATUS、TELEMETRY");
        }
    }

    private static String requireCode(String code) {
        if (code == null) {
            throw invalid("scopeCode", "项目或站点范围须给出编码");
        }
        return code;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    /** LIKE 字面量：转义 {@code \}、{@code %}、{@code _}。 */
    static String likeLiteral(String keyword) {
        return keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** 400 {@code INVALID_REQUEST}，带 {@code path}。 */
    static ApiException invalid(String path, String detail) {
        return ApiException.legacy(HttpStatus.BAD_REQUEST, detail, "INVALID_REQUEST").with("path", path);
    }

    private static ApiException notFound(long id) {
        return ApiException.legacyNotFound("报表计划不存在: " + id);
    }

    private static ApiException scopeNotFound() {
        return ApiException.legacy(HttpStatus.NOT_FOUND, "范围不存在或无权管理", "SCOPE_NOT_FOUND");
    }

    private static ApiException nameExists() {
        return ApiException.legacy(HttpStatus.CONFLICT, "报表名称已存在", "REPORT_NAME_EXISTS");
    }

    private static ApiException versionConflict(ReportSchedule current) {
        return ApiException.legacy(HttpStatus.CONFLICT, "报表计划已被 " + current.getUpdatedByName() + " 修改，请刷新后重试",
                "REPORT_VERSION_CONFLICT")
                .with("version", current.getVersion())
                .with("updatedByName", current.getUpdatedByName());
    }

    /** 并发撞上租户内名称唯一约束时翻译为 409 重名，其他唯一约束原样抛出。 */
    private static RuntimeException translateDuplicate(DuplicateKeyException e) {
        return String.valueOf(e.getMessage()).contains("uk_report_schedule_tenant_name") ? nameExists() : e;
    }
}
