package dev.conduit.server.alarm.notify;

import java.util.Map;
import java.util.LinkedHashMap;
import java.util.function.Function;
import dev.conduit.server.web.Texts;
import dev.conduit.server.web.Localized;
import dev.conduit.server.alarm.AlarmNotificationEntity;
import dev.conduit.server.alarm.AlarmProperties;
import dev.conduit.server.alarm.notify.AlarmMailContent.Facts;
import dev.conduit.server.alarm.notify.AlarmMailContent.Mail;
import dev.conduit.server.notification.MailText;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.AlarmNotifyMapper;
import dev.conduit.server.tenant.system.AlarmNotifyMapper.FactsRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 告警通知发件箱的发送器（V0.5-B spec 5.1、5.2）。server 内一个守护线程（SmartLifecycle，不用 {@code @EnableScheduling}），
 * 每 {@code conduit.alarm.notify-poll}（2 秒）一轮；多实例并行安全。规则运行时只写 PENDING 行，从不在处理器或副作用事务里发邮件。
 *
 * <p><b>认领</b>：经 {@link AlarmNotifyMapper}（{@code callAsSystemQuietly("alarm-notify")}）以 {@code for update skip locked}
 * 一次最多取 100 条到期的 PENDING 行，同一条语句把下次尝试时刻推后 5 分钟作为租约并提交；之后在事务之外发送，
 * 慢 SMTP 不占行锁。租约截止时刻同时是认领令牌：记结果、合并、推后、删除都带 {@code next_attempt_at = 令牌} 条件，
 * 租约过期后被别的实例重新认领的行，原持有者的结果写不进去（尝试次数不会被重复累加）。逐条处理前检查本批已用时间，
 * 达到租约的一半就停止，把未处理的行释放回去（下次尝试时刻改为现在），由任一实例立即再认领，避免慢 SMTP 让批尾的租约过期。
 * 进程在发送后、记结果前退出（或单封发送本身超过租约）时，该行会再发一次（邮件至少一次）。没有通道 Bean 时不认领。
 *
 * <p><b>合并</b>：同一（规则，设备）一个窗口（{@code merge-window}，10 分钟，从上一封<b>发出</b>时起算）内最多一封。
 * 开启 / 恢复行在下列任一成立时标 MERGED（尚未报告），并保证有一封 PENDING 的合并邮件（DIGEST）：窗口未过；
 * 同一（规则，设备）有更早的行仍待发（正在发送或退避重试）；已有待发的合并邮件。合并邮件到点时若窗口又被别的邮件占用就推后，
 * 否则先吸收正在退避重试的行（内容已过时），写明期间开启 X 次、恢复 Y 次与告警当前状态（查告警表）后发送；
 * 发出后把报告过的 MERGED 行的 {@code sent_at} 记为该邮件的发出时刻，若期间又有新合并进来的行，再排一封合并邮件。
 * 因此最终状态一定会送达。
 *
 * <p><b>指派邮件</b>（V0.6-B）：{@code event = ASSIGNED} 的行（{@code rule_id} 为空）认领后单独处理，从不进入合并判断，
 * 不被合并邮件吸收或计数，也不算作合并窗口的「上一封」（相关查询另外显式排除 {@code ASSIGNED}）；发送时复核被指派人，
 * 只发给该用户。
 *
 * <p><b>失败</b>：按库中的尝试次数退避 1 分钟起翻倍、封顶 30 分钟，第 8 次失败后 FAILED；{@code last_error} 只记异常类型与去掉地址的说明。
 * 没有收件人记 SENT、{@code last_error = NO_RECIPIENTS}。WARN 每分钟最多一条；日志只记收件人个数，不记地址与正文。
 */
@Component
public class AlarmNotificationSender implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AlarmNotificationSender.class);

    /** 跨租户系统模式的用途标识。 */
    static final String PURPOSE = "alarm-notify";
    /** 每次认领的最大行数。 */
    static final int CLAIM_LIMIT = 100;
    /** 第几次失败后记 FAILED。 */
    static final int MAX_ATTEMPTS = 8;
    /** 认领后的租约：发送与记结果须在此时间内完成，否则可能被其他实例重发。 */
    static final Duration LEASE = Duration.ofMinutes(5);
    /** 一批处理用时达到这个时长即停止、释放其余行（租约的一半，给最后一封留足余量）。 */
    static final Duration BATCH_BUDGET = LEASE.dividedBy(2);
    static final Duration BACKOFF_BASE = Duration.ofMinutes(1);
    static final Duration BACKOFF_MAX = Duration.ofMinutes(30);
    static final Duration WARN_INTERVAL = Duration.ofMinutes(1);
    static final String NO_RECIPIENTS = "NO_RECIPIENTS";
    static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Shanghai");

    /** 一封通知的投递结果。 */
    private enum Outcome { SENT, NO_RECIPIENTS, FAILED }

    /** 一轮的计数。 */
    private static final class Stats {
        int sent;
        int merged;
        int failed;
    }

    private final AlarmNotifyMapper mapper;
    private final AlarmRecipients recipients;
    private final AlarmNotificationChannel channel;
    private final AlarmProperties props;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final String publicUrl;
    private final Texts texts;
    /** 上次记 WARN 的时刻与其后被压下的失败条数；只在持有本对象锁时读写。 */
    private Instant lastWarn;
    private int suppressed;
    private ScheduledExecutorService timer;

    @Autowired
    public AlarmNotificationSender(AlarmNotifyMapper mapper, AlarmRecipients recipients,
                                   ObjectProvider<AlarmNotificationChannel> channels, AlarmProperties props, Clock clock,
                                   PlatformTransactionManager txManager,
                                   @Value("${conduit.notification.public-url:}") String publicUrl, Texts texts) {
        this(mapper, recipients, channels.orderedStream().findFirst().orElse(null), props, clock,
                new TransactionTemplate(txManager), publicUrl, texts);
    }

    /**
     * 直接指定通道（测试用）。
     *
     * @param channel 通知通道；null 表示未配置（不认领）
     */
    AlarmNotificationSender(AlarmNotifyMapper mapper, AlarmRecipients recipients, AlarmNotificationChannel channel,
                            AlarmProperties props, Clock clock, TransactionTemplate tx, String publicUrl, Texts texts) {
        this.texts = texts;
        this.mapper = mapper;
        this.recipients = recipients;
        this.channel = channel;
        this.props = props;
        this.clock = clock;
        this.tx = tx;
        this.publicUrl = publicUrl;
    }

    /** 启动发送线程（守护线程）；没有通道时不启动，只记一行 INFO。幂等。 */
    @Override
    public synchronized void start() {
        if (timer != null && !timer.isShutdown()) {
            return;
        }
        if (channel == null) {
            log.info("Alarm notification channel not configured; outbox rows stay PENDING");
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "alarm-notifier");
            t.setDaemon(true);
            return t;
        });
        long interval = props.notifyPoll().toMillis();
        timer.scheduleWithFixedDelay(this::runQuietly, interval, interval, TimeUnit.MILLISECONDS);
        log.debug("Alarm notification sender started: channel={} poll={} mergeWindow={}", channel.key(),
                props.notifyPoll(), props.mergeWindow());
    }

    /** 停止发送线程（中断进行中的发送；该行租约到期后由任一实例重发）。 */
    @Override
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return timer != null && !timer.isShutdown();
    }

    /**
     * 定时线程入口：一轮认领满额时接着再来一轮（最多 10 轮）；任何异常都不逃出（否则线程池会静默取消后续执行）。
     */
    void runQuietly() {
        try {
            for (int i = 0; i < 10 && runOnce() >= CLAIM_LIMIT; i++) {
                // 积压时同一个间隔内多处理几批
            }
        } catch (RuntimeException e) {
            warn("Alarm notification round failed: {}", e.toString());
        } catch (Throwable t) {
            log.error("Alarm notification round failed unexpectedly, will retry next run", t);
        }
    }

    /**
     * 执行一轮：认领到期行并逐条处理（按 id 顺序，同一（规则，设备）先旧后新）。单条出错只记日志，该行租约到期后重试。
     *
     * @return 本轮认领的行数；没有通道时为 0（不认领）
     */
    public int runOnce() {
        if (channel == null) {
            return 0;
        }
        Instant claimedAt = clock.instant();
        List<AlarmNotificationEntity> claimed = new ArrayList<>(system(() ->
                mapper.claim(odt(claimedAt), odt(claimedAt.plus(LEASE)), CLAIM_LIMIT)));
        claimed.sort(Comparator.comparing(AlarmNotificationEntity::getId));
        Stats stats = new Stats();
        for (int i = 0; i < claimed.size(); i++) {
            AlarmNotificationEntity n = claimed.get(i);
            if (!clock.instant().isBefore(claimedAt.plus(BATCH_BUDGET))) {
                release(claimed.subList(i, claimed.size()));
                break;
            }
            try {
                if ("DIGEST".equals(n.getEvent())) {
                    digest(n, stats);
                } else if ("ASSIGNED".equals(n.getEvent())) {
                    assigned(n, stats);
                } else {
                    single(n, stats);
                }
            } catch (RuntimeException e) {
                warn("Alarm notification {} processing failed, retry after lease: {}", n.getId(), e.toString());
            }
        }
        if (stats.sent > 0 || stats.merged > 0 || stats.failed > 0) {
            log.info("Alarm notifications: claimed={} sent={} merged={} failed={}", claimed.size(), stats.sent,
                    stats.merged, stats.failed);
        } else if (!claimed.isEmpty()) {
            log.debug("Alarm notifications: claimed={} nothing sent", claimed.size());
        }
        return claimed.size();
    }

    /**
     * 释放本批未处理的行（仍持有租约的才改）：下次尝试时刻改为现在，任一实例下一轮即可认领。同一批的租约令牌相同。
     */
    private void release(List<AlarmNotificationEntity> rest) {
        List<Long> ids = rest.stream().map(AlarmNotificationEntity::getId).toList();
        OffsetDateTime lease = rest.getFirst().getNextAttemptAt();
        Instant now = clock.instant();
        int released = system(() -> mapper.release(ids, lease, odt(now)));
        warn("Alarm notification batch exceeded {} of its lease, released {} unprocessed row(s)", BATCH_BUDGET,
                released);
    }

    /** 开启 / 恢复行：需要合并时标 MERGED 并保证有合并邮件，否则发送。 */
    private void single(AlarmNotificationEntity n, Stats stats) {
        if (n.getRuleId() != null && mergeIfNeeded(n)) {
            stats.merged++;
            return;
        }
        FactsRow f = system(() -> mapper.facts(n.getAlarmId()));
        if (f == null) {
            // 告警已随设备删除（发件箱行同样级联删除），无事可做
            return;
        }
        Facts facts = facts(f);
        Outcome outcome = deliver(n, t -> "RECOVERED".equals(n.getEvent())
                ? AlarmMailContent.recovered(facts, publicUrl, t) : AlarmMailContent.opened(facts, publicUrl, t));
        if (outcome == Outcome.FAILED) {
            stats.failed++;
            return;
        }
        record(n, outcome, stats);
    }

    /** 仍持有租约时记为已发出（无收件人时 {@code last_error = NO_RECIPIENTS}）；已失去租约只记 WARN。 */
    private void record(AlarmNotificationEntity n, Outcome outcome, Stats stats) {
        Instant sentAt = clock.instant();
        int marked = system(() -> mapper.markSent(n.getId(), n.getNextAttemptAt(), odt(sentAt),
                outcome == Outcome.NO_RECIPIENTS ? NO_RECIPIENTS : null));
        if (marked == 0) {
            warn("Alarm notification {} lease lost before recording the result (may be sent twice)", n.getId());
            return;
        }
        stats.sent++;
    }

    /**
     * 指派邮件行（V0.6-B spec 3.2）：不合并、不计算收件人，发送时复核被指派人（{@link AlarmRecipients#assignee}），
     * 只发给该用户；不满足、或发送时告警已关闭（指派后、邮件发出前被关闭，提醒已无意义）记 SENT + {@code NO_RECIPIENTS}。
     * 失败退避、租约令牌与单封开启 / 恢复邮件相同。
     */
    private void assigned(AlarmNotificationEntity n, Stats stats) {
        FactsRow f = system(() -> mapper.facts(n.getAlarmId()));
        if (f == null) {
            return;
        }
        Outcome outcome;
        if (f.getClosedAt() != null) {
            log.debug("Alarm notification {} (ASSIGNED) skipped: alarm already closed", n.getId());
            record(n, Outcome.NO_RECIPIENTS, stats);
            return;
        }
        Optional<AlarmRecipients.Assignee> to = recipients.assignee(n.getTenantId(), n.getDeviceId(),
                n.getRecipientUserId());
        if (to.isEmpty()) {
            log.debug("Alarm notification {} (ASSIGNED) recipient no longer eligible", n.getId());
            outcome = Outcome.NO_RECIPIENTS;
        } else {
            Mail mail = AlarmMailContent.assigned(facts(f), to.get().name(), n.getAssignedByName(), n.getAssignNote(),
                    publicUrl, texts.of(to.get().locale()));
            outcome = send(n, List.of(to.get().email()), mail);
        }
        if (outcome == Outcome.FAILED) {
            stats.failed++;
            return;
        }
        record(n, outcome, stats);
    }

    /**
     * 在一个事务里判断并合并：窗口未过、有更早的行待发或已有待发的合并邮件时，标 MERGED 并保证有合并邮件
     * （排在上一封发出时刻 + 窗口；窗口已过时排在现在 + 窗口）。
     *
     * @return 是否已合并（或已被别处处理），为 false 时调用方发送
     */
    private boolean mergeIfNeeded(AlarmNotificationEntity n) {
        long ruleId = n.getRuleId();
        long deviceId = n.getDeviceId();
        Instant now = clock.instant();
        Duration window = props.mergeWindow();
        return system(() -> Boolean.TRUE.equals(tx.execute(s -> {
            OffsetDateTime last = mapper.lastSent(ruleId, deviceId);
            boolean inWindow = last != null && now.isBefore(last.toInstant().plus(window));
            if (!inWindow && mapper.countOlderPending(ruleId, deviceId, n.getId()) == 0
                    && mapper.countPendingDigest(ruleId, deviceId) == 0) {
                return false;
            }
            if (mapper.markMerged(n.getId(), n.getNextAttemptAt()) == 0) {
                return true;
            }
            Instant due = inWindow ? last.toInstant().plus(window) : now.plus(window);
            mapper.ensureDigest(n.getTenantId(), n.getAlarmId(), ruleId, deviceId, odt(due));
            return true;
        })));
    }

    /** 合并邮件：窗口未过推后；没有可报告的内容删除；否则发送并记已报告的行。 */
    private void digest(AlarmNotificationEntity n, Stats stats) {
        long ruleId = n.getRuleId();
        long deviceId = n.getDeviceId();
        Instant now = clock.instant();
        Duration window = props.mergeWindow();
        OffsetDateTime last = system(() -> mapper.lastSent(ruleId, deviceId));
        if (last != null && now.isBefore(last.toInstant().plus(window))) {
            system(() -> mapper.reschedule(n.getId(), n.getNextAttemptAt(), odt(last.toInstant().plus(window))));
            return;
        }
        List<AlarmNotificationEntity> unreported = system(() -> {
            mapper.absorbRetrying(ruleId, deviceId);
            return mapper.unreported(ruleId, deviceId);
        });
        Long latest = system(() -> mapper.latestAlarm(ruleId, deviceId));
        long alarmId = latest != null ? latest : n.getAlarmId();
        FactsRow f = unreported.isEmpty() ? null : system(() -> mapper.facts(alarmId));
        if (f == null) {
            system(() -> mapper.deleteDigest(n.getId(), n.getNextAttemptAt()));
            return;
        }
        int opened = (int) unreported.stream().filter(u -> "OPENED".equals(u.getEvent())).count();
        int recovered = (int) unreported.stream().filter(u -> "RECOVERED".equals(u.getEvent())).count();
        Outcome outcome = deliver(n, t -> AlarmMailContent.digest(facts(f), opened, recovered,
                last == null ? null : last.toInstant(), publicUrl, t));
        if (outcome == Outcome.FAILED) {
            stats.failed++;
            return;
        }
        Instant sentAt = clock.instant();
        List<Long> ids = unreported.stream().map(AlarmNotificationEntity::getId).toList();
        system(() -> {
            tx.executeWithoutResult(s -> {
                // 先改合并邮件行：并发合并（ensureDigest 的 do update）持有该行锁时在此等待其提交，下面的检查就能看到它的行
                if (mapper.markSent(n.getId(), n.getNextAttemptAt(), odt(sentAt),
                        outcome == Outcome.NO_RECIPIENTS ? NO_RECIPIENTS : null) == 0) {
                    log.debug("Alarm digest {} lease lost before recording the result", n.getId());
                    return;
                }
                mapper.markReported(ids, odt(sentAt));
                if (!mapper.unreported(ruleId, deviceId).isEmpty()) {
                    mapper.ensureDigest(n.getTenantId(), alarmId, ruleId, deviceId, odt(sentAt.plus(window)));
                }
            });
            return null;
        });
        stats.sent++;
    }

    /**
     * 计算收件人，按语言分组、每种语言成文一次并经通道发送；失败时记一次失败（退避或 FAILED）。每组都要试到：
     * 某一组一直被拒收不能让别的语言收不到。有任何一组失败则整条只记一次失败、稍后重试，已发出的组会再收到一次（邮件至少一次）。
     *
     * @param compose 按语言生成邮件
     * @return SENT、NO_RECIPIENTS（未发送，由调用方记 SENT）或 FAILED（已记失败）
     */
    private Outcome deliver(AlarmNotificationEntity n, Function<Localized, Mail> compose) {
        List<String> extra = n.getRuleId() == null ? List.of() : system(() -> mapper.extraEmails(n.getRuleId()));
        String extraLocale = extra == null || extra.isEmpty() ? null
                : system(() -> mapper.ruleCreatorLocale(n.getRuleId()));
        List<AlarmRecipients.Recipient> to = recipients.emails(n.getTenantId(), n.getDeviceId(), extra, extraLocale);
        if (to.isEmpty()) {
            log.debug("Alarm notification {} has no recipients", n.getId());
            return Outcome.NO_RECIPIENTS;
        }
        Map<Localized, List<String>> byLanguage = new LinkedHashMap<>();
        to.forEach(r -> byLanguage.computeIfAbsent(texts.of(r.locale()), t -> new ArrayList<>()).add(r.email()));
        RuntimeException failure = null;
        for (Map.Entry<Localized, List<String>> group : byLanguage.entrySet()) {
            try {
                Mail mail = compose.apply(group.getKey());
                channel.send(group.getValue(), mail.subject(), mail.body());
                log.debug("Alarm notification {} ({}) sent to {} recipient(s)", n.getId(), n.getEvent(),
                        group.getValue().size());
            } catch (RuntimeException e) {
                failure = failure == null ? e : failure;
            }
        }
        if (failure != null) {
            recordFailure(n, failure);
            return Outcome.FAILED;
        }
        return Outcome.SENT;
    }

    /**
     * 经通道发送给给定的收件人；失败时记一次失败（退避或 FAILED）。
     *
     * @return SENT 或 FAILED（已记失败）
     */
    private Outcome send(AlarmNotificationEntity n, List<String> to, Mail mail) {
        try {
            channel.send(to, mail.subject(), mail.body());
            log.debug("Alarm notification {} ({}) sent to {} recipient(s)", n.getId(), n.getEvent(), to.size());
            return Outcome.SENT;
        } catch (RuntimeException e) {
            recordFailure(n, e);
            return Outcome.FAILED;
        }
    }

    /**
     * 记一次失败（仍持有租约时）：尝试次数、FAILED 判断与退避都以库中的次数在 SQL 里计算（见
     * {@link AlarmNotifyMapper#markAttemptFailed}）；已失去租约时不记。WARN 每分钟最多一条。
     */
    private void recordFailure(AlarmNotificationEntity n, RuntimeException e) {
        Instant now = clock.instant();
        String error = MailText.describe(e);
        Integer attempts = system(() -> mapper.markAttemptFailed(n.getId(), n.getNextAttemptAt(), odt(now),
                MAX_ATTEMPTS, BACKOFF_BASE.toSeconds(), BACKOFF_MAX.toSeconds(), error));
        if (attempts == null) {
            warn("Alarm notification {} ({}) failed after its lease was lost, result not recorded: {}", n.getId(),
                    n.getEvent(), error);
            return;
        }
        warn("Alarm notification {} ({}) failed, attempt {}/{}{}: {}", n.getId(), n.getEvent(), attempts,
                MAX_ATTEMPTS, attempts >= MAX_ATTEMPTS ? ", giving up" : "", error);
    }

    /** 限频 WARN：每分钟最多一条，期间被压下的条数记在下一条里；其余降为 DEBUG。 */
    private synchronized void warn(String format, Object... args) {
        Instant now = clock.instant();
        if (lastWarn == null || !now.isBefore(lastWarn.plus(WARN_INTERVAL))) {
            if (suppressed > 0) {
                log.warn("Alarm notification warnings suppressed in the last minute: {}", suppressed);
            }
            log.warn(format, args);
            lastWarn = now;
            suppressed = 0;
        } else {
            suppressed++;
            log.debug(format, args);
        }
    }

    private static Facts facts(FactsRow f) {
        return new Facts(f.getAlarmId(), f.getSeverity(), f.getRuleName(), f.getDeviceName(), f.getDeviceKey(),
                f.getProductName(), f.getSiteName(), zone(f.getTimezone()), f.getStatus(), instant(f.getClosedAt()),
                instant(f.getOpenedAt()), f.getOpenValue(), f.getOpenMessage(), instant(f.getRecoveredAt()),
                f.getRecoverValue(), f.getRecoverReason());
    }

    /** 站点时区；未配置或无法识别时取 Asia/Shanghai（与规则运行时的设备映射一致）。 */
    private static ZoneId zone(String id) {
        if (id == null || id.isBlank()) {
            return DEFAULT_ZONE;
        }
        try {
            return ZoneId.of(id);
        } catch (DateTimeException e) {
            return DEFAULT_ZONE;
        }
    }

    private static Instant instant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime odt(Instant t) {
        return OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }

    private static <T> T system(Supplier<T> action) {
        return TenantContext.callAsSystemQuietly(PURPOSE, action);
    }
}
