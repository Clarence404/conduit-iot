package dev.conduit.server.report;

import dev.conduit.server.web.Texts;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.notification.MailText;
import dev.conduit.server.notification.ReportMailChannel;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import dev.conduit.server.report.ReportMailContent.Attachment;
import dev.conduit.server.report.ReportMailContent.Mail;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.ReportScheduleSystemMapper;
import dev.conduit.server.tenant.system.ReportScheduleSystemMapper.Claim;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 报表运行的发送（V0.6-C spec 5.4、5.5、7.2、10），由 {@link ReportScheduler} 的线程在每轮生成之后调用一次 {@link #runOnce()}。
 *
 * <p><b>认领</b>：只在有邮件通道（{@link ReportMailChannel} Bean）时执行。{@code callAsSystemQuietly("report-schedule")} 内
 * 一条单独提交的语句，至多 5 条到期的 READY 行，状态保持 READY，只把 {@code next_attempt_at} 推到 now + 5 分钟作令牌。
 * 认领与令牌按应用时钟；之后的写回、退避、释放都带令牌与 {@code state = 'READY'} 条件，0 行即已失去租约（结果丢弃、记 WARN）。
 * 逐条处理前检查本批用时，超过租约一半（2.5 分钟）即把其余行释放。
 *
 * <p><b>每条</b>在计划的租户上下文中（不进系统模式）：
 * <ol>
 *   <li>读运行与计划（已删除则无事可做）；定义快照读不出来直接 FAILED(GENERATION_ERROR)，不重试（同生成路径）。</li>
 *   <li>创建超过 {@code send-max-age}（48 小时）的不再发送：有内容 SKIPPED(MAIL_EXPIRED)（内容保留），超限通知 FAILED(TOO_LARGE)。</li>
 *   <li>收件人（{@link ReportRecipients}）：范围取定义快照，站点范围查站点所属项目；每轮每个租户一个
 *   {@link AuthorizationService.UserScopes}，同一轮内复用、不跨轮缓存（撤权下一轮生效）。</li>
 *   <li>附件：未压缩 CSV 不超过 {@code max-attachment-bytes} 作附件，否则正文提示下载；超限（TOO_LARGE）发没有附件的通知。</li>
 *   <li>事务外经通道发送；成功写 SENT（无收件人 NO_RECIPIENTS），超限通知写 FAILED(TOO_LARGE)；失败 {@code attempts + 1}、
 *   退避 1/2/4/8 分钟后重试（保持 READY），第 5 次 FAILED(SEND_ERROR)。</li>
 * </ol>
 * 进程在发送后、记结果前退出时租约到期重发（<b>邮件至少一次</b>）。每次发送一行 INFO（运行 id、收件人个数），
 * 不记地址、主题与正文；{@code last_error} 经 {@link MailText#describe}（去掉地址）；WARN 每分钟最多一条。
 */
@Component
public class ReportSendWorker {

    private static final Logger log = LoggerFactory.getLogger(ReportSendWorker.class);

    /** 每轮最多认领的条数。 */
    static final int CLAIM_LIMIT = 5;
    /** 发送租约：发送与记结果须在此时间内完成，否则可能被其他实例重发。 */
    static final Duration LEASE = Duration.ofMinutes(5);
    /** 同类 WARN 的最短间隔。 */
    static final Duration WARN_INTERVAL = Duration.ofMinutes(1);

    private final ReportScheduleSystemMapper systemMapper;
    private final ReportRunMapper runs;
    private final ReportScheduleMapper schedules;
    private final SiteMapper sites;
    private final ReportRecipients recipients;
    private final AuthorizationService authorization;
    private final ReportProperties props;
    private final ObjectMapper json;
    private final String publicUrl;
    private final Texts texts;
    private final ReportMailChannel configured;

    /** 邮件通道；null 表示未配置（不认领）。测试可替换（同包可见）。 */
    volatile ReportMailChannel channel;
    /** 时钟；测试可替换为可前进的时钟（同包可见）。 */
    volatile Clock clock;
    /** 附件上限，取自 {@code conduit.report.max-attachment-bytes}；测试可调小（同包可见）。 */
    volatile long maxAttachmentBytes;
    /** 测试钩子：邮件发出之后、写回之前以认领回调（用来改掉令牌或推进时钟）；生产为 null。 */
    volatile Consumer<Claim> afterSend;
    /** 上次记 WARN 的时刻；测试可清空（同包可见）。 */
    Instant lastWarn;

    public ReportSendWorker(ReportScheduleSystemMapper systemMapper, ReportRunMapper runs,
                            ReportScheduleMapper schedules, SiteMapper sites, ReportRecipients recipients,
                            AuthorizationService authorization, ReportProperties props, ObjectMapper json,
                            ObjectProvider<ReportMailChannel> channels, Clock clock,
                            @Value("${conduit.notification.public-url:}") String publicUrl, Texts texts) {
        this.texts = texts;
        this.systemMapper = systemMapper;
        this.runs = runs;
        this.schedules = schedules;
        this.sites = sites;
        this.recipients = recipients;
        this.authorization = authorization;
        this.props = props;
        this.json = json;
        this.publicUrl = publicUrl;
        this.configured = channels.orderedStream().findFirst().orElse(null);
        this.channel = configured;
        this.clock = clock;
        this.maxAttachmentBytes = props.maxAttachmentBytes().toBytes();
    }

    /** 容器中配置的邮件通道（没有 Bean 时为 null）。 */
    ReportMailChannel configuredChannel() {
        return configured;
    }

    /**
     * 一轮发送：没有通道时不认领；否则认领至多 5 条并逐条处理，本批用时超过租约一半时把其余行释放。
     *
     * @return 认领到的条数（含被释放的）；没有通道时为 0
     */
    public int runOnce() {
        ReportMailChannel ch = channel;
        if (ch == null) {
            return 0;
        }
        Clock c = clock;
        Instant started = now(c);
        List<Claim> claims = new ArrayList<>(TenantContext.callAsSystemQuietly(ReportScheduler.PURPOSE,
                () -> systemMapper.claimSend(started, started.plus(LEASE), CLAIM_LIMIT)));
        claims.sort(Comparator.comparing(Claim::due).thenComparingLong(Claim::id));
        Instant halfLease = started.plus(LEASE.dividedBy(2));
        Map<Long, AuthorizationService.UserScopes> scopes = new HashMap<>();
        for (int i = 0; i < claims.size(); i++) {
            Claim claim = claims.get(i);
            if (now(c).isAfter(halfLease)) {
                release(claims.subList(i, claims.size()), c);
                break;
            }
            try {
                TenantContext.runAs(claim.tenantId(), () -> process(claim, c, ch, scopes));
            } catch (VirtualMachineError e) {
                if (!(e instanceof StackOverflowError)) {
                    throw e;
                }
                recordUnexpected(claim, c, e);
            } catch (Throwable e) {
                recordUnexpected(claim, c, e);
            }
        }
        return claims.size();
    }

    /** 释放本批其余行（令牌与 READY 条件），立即可被重新认领。 */
    private void release(List<Claim> rest, Clock c) {
        Instant now = now(c);
        int released = 0;
        for (Claim claim : rest) {
            released += TenantContext.callAs(claim.tenantId(),
                    () -> runs.release(claim.id(), claim.token(), RunState.READY, now));
        }
        warn(c, "Report send batch exceeded half of its lease, released {} run(s)", released);
    }

    /** 处理一条认领的运行（已在计划的租户上下文中）。 */
    private void process(Claim claim, Clock c, ReportMailChannel ch,
                         Map<Long, AuthorizationService.UserScopes> scopes) {
        ReportRun run = runs.selectById(claim.id());
        ReportSchedule schedule = schedules.selectById(claim.scheduleId());
        if (run == null || schedule == null || run.getState() != RunState.READY) {
            return;   // 计划或运行已删除（运行随计划级联删除）
        }
        boolean tooLarge = run.getReason() == RunReason.TOO_LARGE;
        Instant now = now(c);
        if (run.getCreatedAt() != null && run.getCreatedAt().toInstant().isBefore(now.minus(props.sendMaxAge()))) {
            expire(claim, c, tooLarge);
            return;
        }
        ReportDefinition def;
        try {
            def = ReportDefinition.fromJson(json, run.getDefinition());
        } catch (IllegalArgumentException e) {
            // 定义快照读不出来（只在数据被直接改坏时出现）：与生成路径一致，直接 FAILED(GENERATION_ERROR)、不重试——
            // 同样的快照重试只会得到同样的结果（最终审查修复）
            String error = MailText.describe(new ReportGenerator.CorruptSnapshotException("definition", e));
            warn(c, "Report run {} has a corrupt snapshot: {}", claim.id(), error);
            finish(claim, c, RunState.FAILED, RunReason.GENERATION_ERROR, error, null);
            return;
        }
        Long[] scope = scopeIds(def.scope());
        AuthorizationService.UserScopes us = scopes.computeIfAbsent(claim.tenantId(), t -> authorization.userScopes());
        List<String> to = recipients.emails(schedule, def.type(), scope[0], scope[1], us);

        Attachment kind;
        byte[] gz = null;
        if (tooLarge) {
            kind = Attachment.TOO_LARGE;
        } else {
            gz = runs.selectContent(claim.id());
            if (gz == null) {
                warn(c, "Report run {} is READY without content", claim.id());
                finish(claim, c, RunState.FAILED, RunReason.SEND_ERROR, "报表内容缺失", null);
                return;
            }
            long size = run.getSizeBytes() == null ? Long.MAX_VALUE : run.getSizeBytes();
            kind = size <= maxAttachmentBytes ? Attachment.ATTACHED : Attachment.TOO_BIG_TO_ATTACH;
        }
        RunState done = tooLarge ? RunState.FAILED : RunState.SENT;
        if (to.isEmpty()) {
            RunReason reason = tooLarge ? RunReason.TOO_LARGE : RunReason.NO_RECIPIENTS;
            if (runs.completeSend(claim.id(), claim.token(), done, reason, 0, tooLarge ? null : now) == 0) {
                warn(c, "Report run {} lost its lease during sending, result discarded", claim.id());
                return;
            }
            log.info("Report run without recipients: run={} schedule={} state={}", claim.id(), claim.scheduleId(),
                    done);
            return;
        }
        String attachmentName = null;
        byte[] attachment = null;
        if (kind == Attachment.ATTACHED) {
            try {
                attachment = inflate(gz);
            } catch (ReportContent.CorruptContentException e) {
                warn(c, "Report run {} has corrupt content: {}", claim.id(), MailText.describe(e));
                finish(claim, c, RunState.FAILED, RunReason.SEND_ERROR, MailText.describe(e), null);
                return;
            }
            attachmentName = ReportFiles.fileName(def.name(), run.getPeriodLabel());
        }
        Mail mail = ReportMailContent.compose(def, run, claim.scheduleId(), kind, publicUrl,
                texts.of(run.getLocale()));
        try {
            ch.send(to, mail.subject(), mail.body(), attachmentName, attachment);
        } catch (RuntimeException e) {
            failed(claim, c, run.getAttempts() == null ? 0 : run.getAttempts(), e);
            return;
        }
        Consumer<Claim> hook = afterSend;
        if (hook != null) {
            hook.accept(claim);
        }
        if (runs.completeSend(claim.id(), claim.token(), done, tooLarge ? RunReason.TOO_LARGE : null, to.size(),
                now(c)) == 0) {
            warn(c, "Report run {} lost its lease during sending, result discarded", claim.id());
            return;
        }
        log.info("Report sent: run={} schedule={} recipients={} attachment={}", claim.id(), claim.scheduleId(),
                to.size(), kind);
    }

    /** 超过可发送时限：有内容 SKIPPED(MAIL_EXPIRED)，超限通知 FAILED(TOO_LARGE)。 */
    private void expire(Claim claim, Clock c, boolean tooLarge) {
        if (tooLarge) {
            finish(claim, c, RunState.FAILED, RunReason.TOO_LARGE, null, null);
        } else {
            finish(claim, c, RunState.SKIPPED, RunReason.MAIL_EXPIRED, null, null);
        }
    }

    /**
     * 范围的（项目 id，站点 id）：取定义快照；站点范围查站点所属项目（站点已不存在时项目为 null，按全租户要求判断，更严）。
     */
    private Long[] scopeIds(ScopeSnapshot s) {
        if (s == null || s.id() == null || ReportDefinition.SCOPE_TENANT.equals(s.type())) {
            return new Long[]{null, null};
        }
        if (ReportDefinition.SCOPE_PROJECT.equals(s.type())) {
            return new Long[]{s.id(), null};
        }
        Site site = AuthorizationContext.unscoped(() -> sites.selectById(s.id()));
        return new Long[]{site == null ? null : site.getProjectId(), s.id()};
    }

    /** 逃出 {@link #process} 的异常：非致命 Error 直接 FAILED(SEND_ERROR)；运行时异常按可重试计次。记录再失败只记 WARN。 */
    private void recordUnexpected(Claim claim, Clock c, Throwable e) {
        try {
            TenantContext.runAs(claim.tenantId(), () -> {
                if (e instanceof Error) {
                    warn(c, "Report run {} send error: {}", claim.id(), MailText.describe(e));
                    finish(claim, c, RunState.FAILED, RunReason.SEND_ERROR, MailText.describe(e), attemptsOf(claim) + 1);
                } else {
                    failed(claim, c, attemptsOf(claim),
                            e instanceof RuntimeException re ? re : new RuntimeException(e));
                }
            });
        } catch (RuntimeException again) {
            warn(c, "Report run {} send failure could not be recorded: {} (after {})", claim.id(),
                    MailText.describe(again), MailText.describe(e));
        }
    }

    private int attemptsOf(Claim claim) {
        ReportRun run = runs.selectById(claim.id());
        return run == null || run.getAttempts() == null ? 0 : run.getAttempts();
    }

    /**
     * 发送失败（一律可重试）：{@code attempts + 1}，退避后保持 READY；第 5 次 FAILED(SEND_ERROR)。
     *
     * @param previousAttempts 本次之前库中已累计的失败次数（生成成功时已清零）
     */
    private void failed(Claim claim, Clock c, int previousAttempts, RuntimeException e) {
        String error = MailText.describe(e);
        int attempts = previousAttempts + 1;
        if (attempts >= ReportFailures.MAX_ATTEMPTS) {
            warn(c, "Report run {} send failed after {} attempts: {}", claim.id(), attempts, error);
            finish(claim, c, RunState.FAILED, RunReason.SEND_ERROR, error, attempts);
            return;
        }
        Instant next = now(c).plus(ReportFailures.backoff(attempts));
        if (runs.retry(claim.id(), claim.token(), RunState.READY, attempts, next, error, RunState.READY) == 0) {
            warn(c, "Report run {} lost its lease during sending, result discarded", claim.id());
            return;
        }
        warn(c, "Report run {} send failed (attempt {}), retry at {}: {}", claim.id(), attempts, next, error);
    }

    /** 由 READY 结束为终态（带令牌条件）。 */
    private void finish(Claim claim, Clock c, RunState state, RunReason reason, String error, Integer attempts) {
        if (runs.finish(claim.id(), claim.token(), RunState.READY, state, reason, error, attempts) == 0) {
            warn(c, "Report run {} lost its lease during sending, result discarded", claim.id());
            return;
        }
        log.info("Report run ended: run={} schedule={} state={} reason={}", claim.id(), claim.scheduleId(), state,
                reason);
    }

    private static byte[] inflate(byte[] gz) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ReportContent.inflateTo(gz, out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);   // 写内存不会失败
        }
        return out.toByteArray();
    }

    /** 应用时钟的当前时刻，截到微秒（与 PostgreSQL timestamptz 精度一致）。 */
    private static Instant now(Clock c) {
        return c.instant().truncatedTo(ChronoUnit.MICROS);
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
