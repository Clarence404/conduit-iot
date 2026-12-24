package dev.conduit.server.report;

import dev.conduit.server.web.Texts;
import dev.conduit.server.web.Localized;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.export.ExportSupport;
import dev.conduit.server.notification.MailText;
import dev.conduit.server.report.ReportGenerator.GenerationContext;
import dev.conduit.server.report.ReportGenerator.Generated;
import dev.conduit.server.report.ReportGenerator.RowLimitException;
import dev.conduit.server.report.ReportScopeResolver.Resolved;
import dev.conduit.server.report.ReportScopeResolver.ScopeGoneException;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.ReportScheduleSystemMapper;
import dev.conduit.server.tenant.system.ReportScheduleSystemMapper.Claim;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 报表运行的生成（V0.6-C spec 5.3～5.5、6.2），由 {@link ReportScheduler} 的线程每轮调用一次 {@link #runOnce()}。
 *
 * <p><b>认领</b>：{@code callAsSystemQuietly("report-schedule")} 内一条单独提交的语句，至多 5 条到期的 PENDING 与租约过期的
 * GENERATING，置 GENERATING 并把 {@code next_attempt_at} 推到 now + 租约（10 分钟）作令牌。租约过期的 GENERATING 是上次生成
 * 中途中断（进程退出），重新认领计一次失败；再计一次就到上限的先行记 FAILED(GENERATION_ERROR)，不再认领。认领与令牌一律按应用时钟。
 * 之后的写回、退避、释放都带令牌条件，0 行即已失去租约（结果丢弃、记 WARN）。逐条处理前检查本批用时，超过租约一半即把其余行释放。
 *
 * <p><b>每条</b>在计划的租户上下文中（不进系统模式）：
 * <ol>
 *   <li>读运行与计划（已删除则无事可做）；读定义快照与时区（快照损坏记 FAILED(GENERATION_ERROR)）。</li>
 *   <li>按快照编码重新解析范围（{@link ReportScopeResolver}）：解析不到 → FAILED(SCOPE_NOT_FOUND)，计划自动停用。</li>
 *   <li>执行身份复核（{@link ReportRunIdentity}）：不通过 → SKIPPED(原因)，除 TENANT_DISABLED 外计划自动停用。</li>
 *   <li>enforce / read-only 下设 {@code AuthorizationContext(负责人快照, 类型的数据权限)}（finally 清除），shadow 下不设；
 *   按类型生成，边写边 gzip 到内存（{@link ReportContent}）。</li>
 *   <li>成功写 READY + 内容；行数或字节超限写 READY + TOO_LARGE（无内容）；失败按 {@link ReportFailures} 分类：可重试的
 *   {@code attempts + 1}、退避后退回 PENDING，第 5 次 FAILED(GENERATION_ERROR)；400 / 500 直接 FAILED(QUERY_ERROR)。</li>
 * </ol>
 * 单线程顺序生成：每实例同时至多一份报表在内存中。生成一行 INFO（运行、计划、类型、行数、字节、耗时），不记内容与摘要；
 * {@code last_error} 经 {@link MailText#describe}；WARN 每分钟最多一条。
 */
@Component
public class ReportGenerationWorker {

    private static final Logger log = LoggerFactory.getLogger(ReportGenerationWorker.class);

    /** 每轮最多认领的条数。 */
    static final int CLAIM_LIMIT = 5;
    /** 同类 WARN 的最短间隔。 */
    static final Duration WARN_INTERVAL = Duration.ofMinutes(1);
    private static final double MIB = 1024.0 * 1024.0;

    private final ReportScheduleSystemMapper systemMapper;
    private final ReportRunMapper runs;
    private final ReportScheduleMapper schedules;
    private final ReportScopeResolver scopes;
    private final ReportRunIdentity identity;
    private final Map<ReportType, ReportGenerator> generators = new EnumMap<>(ReportType.class);
    private final ReportProperties props;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Texts texts;

    /** 时钟；测试可替换为可前进的时钟（同包可见）。 */
    volatile Clock clock;
    /** 未压缩内容上限，取自 {@code conduit.report.max-content-bytes}；测试可调小（同包可见）。 */
    volatile long maxContentBytes;
    /** 测试钩子：生成完成、写回之前以认领回调（用来改掉令牌或推进时钟）；生产为 null。 */
    volatile Consumer<Claim> afterGenerate;
    /** 测试钩子：读出运行之后、生成之前以认领回调（用来模拟生成前步骤抛异常）；生产为 null。 */
    volatile Consumer<Claim> beforeGenerate;

    private Instant lastWarn;

    public ReportGenerationWorker(ReportScheduleSystemMapper systemMapper, ReportRunMapper runs,
                                  ReportScheduleMapper schedules, ReportScopeResolver scopes,
                                  ReportRunIdentity identity, List<ReportGenerator> generators,
                                  ReportProperties props, ObjectMapper json, PlatformTransactionManager txManager,
                                  Clock clock, Texts texts) {
        this.texts = texts;
        this.systemMapper = systemMapper;
        this.runs = runs;
        this.schedules = schedules;
        this.scopes = scopes;
        this.identity = identity;
        for (ReportGenerator g : generators) {
            if (this.generators.put(g.type(), g) != null) {
                throw new IllegalStateException("Duplicate report generator: " + g.type());
            }
        }
        for (ReportType t : ReportType.values()) {
            if (!this.generators.containsKey(t)) {
                throw new IllegalStateException("Missing report generator: " + t);
            }
        }
        this.props = props;
        this.json = json;
        this.tx = new TransactionTemplate(txManager);
        this.clock = clock;
        this.maxContentBytes = props.maxContentBytes().toBytes();
    }

    /**
     * 一轮生成：认领至多 5 条并逐条处理；本批用时超过租约一半时把其余行释放。
     *
     * @return 认领到的条数（含被释放的）
     */
    public int runOnce() {
        Clock c = clock;
        Instant started = now(c);
        Duration lease = props.lease();
        int crashed = TenantContext.callAsSystemQuietly(ReportScheduler.PURPOSE,
                () -> systemMapper.failCrashedGenerations(started, ReportFailures.MAX_ATTEMPTS));
        if (crashed > 0) {
            log.info("Report runs failed after repeated interrupted generations: count={}", crashed);
        }
        List<Claim> claims = new ArrayList<>(TenantContext.callAsSystemQuietly(ReportScheduler.PURPOSE,
                () -> systemMapper.claimGeneration(started, started.plus(lease), CLAIM_LIMIT)));
        // 按认领前的到期时刻处理（RETURNING 的行序不保证）
        claims.sort(Comparator.comparing(Claim::due).thenComparingLong(Claim::id));
        Instant halfLease = started.plus(lease.dividedBy(2));
        for (int i = 0; i < claims.size(); i++) {
            Claim claim = claims.get(i);
            if (now(c).isAfter(halfLease)) {
                release(claims.subList(i, claims.size()), c);
                break;
            }
            try {
                TenantContext.runAs(claim.tenantId(), () -> process(claim, c));
            } catch (VirtualMachineError e) {
                if (!(e instanceof StackOverflowError)) {
                    throw e;   // OutOfMemoryError 等：进程状态不可信，交给 ExitOnOutOfMemoryError / 循环外层
                }
                recordUnexpected(claim, c, e);
            } catch (Throwable e) {
                recordUnexpected(claim, c, e);
            }
        }
        return claims.size();
    }

    /**
     * 逃出 {@link #process} 的异常（每条运行各自兜底，不让一条运行永远停在 GENERATING、没有错误也不计次数）：
     * 非致命 {@link Error}（{@code StackOverflowError}、{@code LinkageError} 等）直接 FAILED(GENERATION_ERROR)，不重试；
     * 运行时异常（含写回失败）按 {@link ReportFailures} 分类计入重试。记录本身再失败（数据库不可用）只记 WARN，租约到期后重新认领。
     */
    private void recordUnexpected(Claim claim, Clock c, Throwable e) {
        try {
            TenantContext.runAs(claim.tenantId(), () -> {
                if (e instanceof Error) {
                    warn(c, "Report run {} generation error: {}", claim.id(), MailText.describe(e));
                    end(claim, c, RunState.FAILED, RunReason.GENERATION_ERROR, MailText.describe(e), null,
                            attemptsOf(claim) + 1);
                } else {
                    failed(claim, c, attemptsOf(claim),
                            e instanceof RuntimeException re ? re : new RuntimeException(e));
                }
            });
        } catch (RuntimeException again) {
            warn(c, "Report run {} failure could not be recorded: {} (after {})", claim.id(), MailText.describe(again),
                    MailText.describe(e));
        }
    }

    /** 运行已失败的次数；运行不存在为 0。 */
    private int attemptsOf(Claim claim) {
        ReportRun run = runs.selectById(claim.id());
        return run == null || run.getAttempts() == null ? 0 : run.getAttempts();
    }

    /** 释放本批其余行（令牌条件，状态不变），立即可被重新认领。 */
    private void release(List<Claim> rest, Clock c) {
        Instant now = now(c);
        int released = 0;
        for (Claim claim : rest) {
            released += TenantContext.callAs(claim.tenantId(),
                    () -> runs.release(claim.id(), claim.token(), RunState.GENERATING, now));
        }
        log.debug("Report generation batch over half lease, released {} runs", released);
    }

    /**
     * 处理一条认领的运行（已在计划的租户上下文中）。生成前各步（读运行与计划、解析快照、范围、身份复核）抛出的运行时异常
     * 同样经 {@link #failed} 分类计次（运行没读出来时按 0 次计），不会让运行停在 GENERATING。
     */
    private void process(Claim claim, Clock c) {
        ReportRun run = null;
        ReportDefinition def;
        ZoneId zone;
        Resolved scope;
        ReportRunIdentity.Result who;
        try {
            run = runs.selectById(claim.id());
            ReportSchedule schedule = schedules.selectById(claim.scheduleId());
            if (run == null || schedule == null) {
                return;   // 计划或运行已删除（运行随计划级联删除）
            }
            Consumer<Claim> hook = beforeGenerate;
            if (hook != null) {
                hook.accept(claim);
            }
            try {
                def = ReportDefinition.fromJson(json, run.getDefinition());
                zone = ReportZones.parse(def.timezone());
            } catch (IllegalArgumentException | DateTimeException | dev.conduit.server.web.ApiException e) {
                throw new ReportGenerator.CorruptSnapshotException("definition", e);
            }
            ReportType type = def.type();
            try {
                scope = scopes.resolve(def.scope(), type.dataPermission());
            } catch (ScopeGoneException e) {
                end(claim, c, RunState.FAILED, RunReason.SCOPE_NOT_FOUND, null,
                        new Disable(ReportSchedule.DISABLED_SCOPE_NOT_FOUND, schedule));
                return;
            }
            who = identity.check(schedule, type, scope.projectId(), scope.siteId());
            if (!who.allowed()) {
                Disable disable = who.denied() == RunReason.TENANT_DISABLED ? null
                        : new Disable(who.denied().name(), schedule);
                end(claim, c, RunState.SKIPPED, who.denied(), null, disable);
                return;
            }
        } catch (ReportGenerator.CorruptSnapshotException e) {
            corrupt(claim, c, e);
            return;
        } catch (RuntimeException e) {
            failed(claim, c, run == null || run.getAttempts() == null ? 0 : run.getAttempts(), e);
            return;
        }
        generate(claim, c, run, def, zone, scope, who);
    }

    /** 快照损坏（定义或参数读不出来）：FAILED(GENERATION_ERROR)，不重试——同样的快照重试只会得到同样的结果。 */
    private void corrupt(Claim claim, Clock c, ReportGenerator.CorruptSnapshotException e) {
        warn(c, "Report run {} has a corrupt snapshot: {}", claim.id(), MailText.describe(e));
        end(claim, c, RunState.FAILED, RunReason.GENERATION_ERROR, MailText.describe(e), null);
    }

    /** 生成并写回结果。 */
    private void generate(Claim claim, Clock c, ReportRun run, ReportDefinition def, ZoneId zone, Resolved scope,
                          ReportRunIdentity.Result who) {
        long startedNanos = System.nanoTime();
        ReportGenerator generator = generators.get(def.type());
        // 报表语言跟随负责人，在这里取一次并记在运行上：附件、摘要与之后的邮件一致
        Localized t = texts.of(who.locale());
        GenerationContext ctx = new GenerationContext(run, def, who.actor(), scope, zone, t);
        ReportContent content = new ReportContent(maxContentBytes);
        Generated[] result = new Generated[1];
        byte[] gz;
        try {
            if (who.scope() != null) {
                AuthorizationContext.set(who.scope(), def.type().dataPermission());
            }
            ExportSupport.writeTo(content.writer(), csv -> {
                result[0] = generator.generate(ctx, csv);
                return result[0].rows();
            });
            gz = content.gzipped();
        } catch (RowLimitException e) {
            tooLarge(claim, c, t.get("summary.tooManyRows", e.total(), e.limit()), t);
            return;
        } catch (ReportContent.TooLargeException e) {
            tooLarge(claim, c, t.get("summary.tooManyBytes", mib(maxContentBytes)), t);
            return;
        } catch (ReportGenerator.CorruptSnapshotException e) {
            corrupt(claim, c, e);
            return;
        } catch (Exception e) {
            failed(claim, c, run.getAttempts() == null ? 0 : run.getAttempts(), e);
            return;
        } finally {
            AuthorizationContext.clear();
        }
        Consumer<Claim> hook = afterGenerate;
        if (hook != null) {
            hook.accept(claim);
        }
        long size = content.uncompressedBytes();
        int n = runs.completeGeneration(claim.id(), claim.token(), gz, result[0].rows(), size,
                ReportGenerator.truncateSummary(result[0].summary()), t.tag(), now(c));
        if (n == 0) {
            warn(c, "Report run {} lost its lease during generation, result discarded", claim.id());
            return;
        }
        log.info("Report generated: run={} schedule={} type={} rows={} bytes={} millis={}", claim.id(),
                claim.scheduleId(), def.type(), result[0].rows(), size, (System.nanoTime() - startedNanos) / 1_000_000);
    }

    /** 超限：READY + TOO_LARGE，不存内容。 */
    private void tooLarge(Claim claim, Clock c, String summary, Localized t) {
        if (runs.markTooLarge(claim.id(), claim.token(), summary, t.tag(), now(c)) == 0) {
            warn(c, "Report run {} lost its lease during generation, result discarded", claim.id());
            return;
        }
        log.info("Report too large: run={} schedule={}", claim.id(), claim.scheduleId());
    }

    /**
     * 生成失败：按分类重试或结束。
     *
     * @param previousAttempts 本次之前库中已累计的失败次数
     */
    private void failed(Claim claim, Clock c, int previousAttempts, Exception e) {
        String error = MailText.describe(e);
        if (ReportFailures.classify(e) == ReportFailures.Kind.QUERY_ERROR) {
            warn(c, "Report run {} query rejected: {}", claim.id(), error);
            end(claim, c, RunState.FAILED, RunReason.QUERY_ERROR, error, null);
            return;
        }
        int attempts = previousAttempts + 1;
        if (attempts >= ReportFailures.MAX_ATTEMPTS) {
            warn(c, "Report run {} failed after {} attempts: {}", claim.id(), attempts, error);
            end(claim, c, RunState.FAILED, RunReason.GENERATION_ERROR, error, null, attempts);
            return;
        }
        Instant next = now(c).plus(ReportFailures.backoff(attempts));
        if (runs.retry(claim.id(), claim.token(), RunState.GENERATING, attempts, next, error, RunState.PENDING) == 0) {
            warn(c, "Report run {} lost its lease during generation, result discarded", claim.id());
            return;
        }
        warn(c, "Report run {} generation failed (attempt {}), retry at {}: {}", claim.id(), attempts, next, error);
    }

    /**
     * 自动停用请求：原因与复核时读到的计划（负责人、名称、类型）。
     *
     * @param reason       停用原因
     * @param checkedOwner 复核时的负责人 id；写回时只在负责人仍是它时停用（最终审查修复：复核与写回之间他人启用、负责人换人
     *                     时不撤销别人的启用）
     * @param name         计划名称（日志）
     * @param type         报表类型（日志）
     */
    private record Disable(String reason, Long checkedOwner, String name, ReportType type) {
        Disable(String reason, ReportSchedule s) {
            this(reason, s.getOwnerUserId(), s.getName(), s.getType());
        }
    }

    /**
     * 结束为终态；{@code disable} 非空时同一事务自动停用计划（只在写回成功、且负责人仍是复核时那位时）。
     */
    private void end(Claim claim, Clock c, RunState state, RunReason reason, String error, Disable disable) {
        end(claim, c, state, reason, error, disable, null);
    }

    /**
     * 同 {@link #end(Claim, Clock, RunState, RunReason, String, String)}；{@code attempts} 非空时同一语句写失败次数
     * （重试耗尽的第 5 次失败）。写回只改仍为 GENERATING 的行（提交确认丢失后的重试不会改回终态）。
     */
    private void end(Claim claim, Clock c, RunState state, RunReason reason, String error, Disable disable,
                     Integer attempts) {
        Boolean done = tx.execute(st -> {
            if (runs.finish(claim.id(), claim.token(), RunState.GENERATING, state, reason, error, attempts) == 0) {
                return false;
            }
            if (disable != null) {
                if (schedules.autoDisable(claim.scheduleId(), disable.reason(), disable.checkedOwner()) > 0) {
                    log.info("Report schedule auto-disabled: schedule={} name={} type={} reason={}",
                            claim.scheduleId(), disable.name(), disable.type(), disable.reason());
                } else {
                    log.debug("Report schedule {} not auto-disabled: deleted or owner changed", claim.scheduleId());
                }
            }
            return true;
        });
        if (!Boolean.TRUE.equals(done)) {
            warn(c, "Report run {} lost its lease during generation, result discarded", claim.id());
            return;
        }
        log.info("Report run ended: run={} schedule={} state={} reason={}", claim.id(), claim.scheduleId(), state,
                reason);
    }

    /** 应用时钟的当前时刻，截到微秒（与 PostgreSQL timestamptz 精度一致）。 */
    private static Instant now(Clock c) {
        return c.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static String mib(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / MIB);
    }

    /** WARN 每分钟最多一条，其余降为 DEBUG。 */
    private synchronized void warn(Clock c, String format, Object... args) {
        Instant now = c.instant();
        if (lastWarn == null || !now.isBefore(lastWarn.plus(WARN_INTERVAL))) {
            lastWarn = now;
            log.warn(format, args);
        } else if (log.isDebugEnabled()) {
            log.debug(format, args);
        }
    }
}
