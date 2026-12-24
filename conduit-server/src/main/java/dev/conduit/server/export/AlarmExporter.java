package dev.conduit.server.export;

import dev.conduit.server.alarm.notify.AlarmMailContent;
import dev.conduit.server.web.Texts;
import dev.conduit.server.web.Localized;
import dev.conduit.server.alarm.AlarmDtos.AlarmView;
import dev.conduit.server.alarm.AlarmDtos.UserRef;
import dev.conduit.server.alarm.AlarmEventMapper;
import dev.conduit.server.alarm.AlarmService;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.organization.OrganizationScope;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

/**
 * 告警 CSV 导出（V0.6-B spec 4.3）：与告警列表同一筛选（{@link AlarmService#count} / {@link AlarmService#page}），
 * 先计数，超过 {@code conduit.export.max-rows} 整次拒绝；再按列表顺序键集分页（每页 1,000 条）、逐页写出。
 * 评论数每页一次 GROUP BY；指派人写显示名，没有显示名写用户名。列名、级别、状态、规则类型与系统说明按语言写出（国际化 B），恢复原因 MANUAL 写「手工关闭」。
 */
@Component
public class AlarmExporter {

    static final int CHUNK = 1000;

    /** 列数（两种语言的列头列数、顺序相同）。 */
    private static final int COLUMNS = 22;

    /**
     * 写出一行后的回调（V0.6-C 报表在写行的同一遍中累计摘要）。
     */
    @FunctionalInterface
    public interface RowListener {
        /** 一条告警的行已写出。 */
        void onRow(AlarmView alarm);
    }

    /**
     * 告警列表的筛选参数（含义同 {@code GET /api/v1/alarms}）。
     */
    public record Filter(String state, String severity, String type, String productKey, String deviceKey, Long from,
                         Long to, OrganizationScope scope, String assignee) {
    }

    private final AlarmService alarms;
    private final AlarmEventMapper events;
    private final ExportProperties properties;
    private final Clock clock;
    private final Texts texts;

    public AlarmExporter(AlarmService alarms, AlarmEventMapper events, ExportProperties properties, Clock clock,
                         Texts texts) {
        this.texts = texts;
        this.alarms = alarms;
        this.events = events;
        this.properties = properties;
        this.clock = clock;
    }

    /** 每页条数；测试可调小以覆盖多页（同包可见）。 */
    volatile int chunkSize = CHUNK;
    /** 测试钩子：每写完一页后以页序号（从 1 开始）回调，用来在两页之间改数据；生产为 null。 */
    volatile IntConsumer afterPage;

    /**
     * 导出调用者可见、符合筛选的告警。筛选只解析一次（产品、设备、指派人各查一次库）；先计数判断上限，再经
     * {@link #writeRows} 按列表顺序键集分页写出，以 {@code max-rows} 为安全上限。
     *
     * @throws dev.conduit.server.web.ApiException 400 筛选参数非法、400 {@code EXPORT_TOO_LARGE}（都在写出之前）
     */
    public void export(AuthPrincipal actor, Filter f, ZoneId zone, HttpServletResponse response) {
        long started = System.nanoTime();
        AlarmService.AlarmQuery query = alarms.prepare(actor, f.state(), f.severity(), f.type(), f.productKey(),
                f.deviceKey(), f.from(), f.to(), f.scope(), f.assignee());
        int limit = properties.maxRows();
        long total = alarms.count(query);
        if (total > limit) {
            throw ExportSupport.tooLarge(total, limit);
        }
        Localized t = texts.current();
        ExportSupport.attachment(response, t.get("csv.file.alarm"), clock.instant(), zone);
        ExportSupport.write(response, "alarm", actor.username(), started,
                csv -> writeRows(actor, query, zone, csv, limit, null, t));
    }

    /**
     * 写表头与各行（HTTP 导出与 V0.6-C 告警汇总报表共用）：按列表顺序键集分页（游标 = 上一页最后一条的开启时刻与 id，
     * 每页 1,000 条），翻页期间被确认、关闭或新开的告警不会让后面的行被跳过；评论数每页一次 {@code countComments}。
     * 某页不满即结束，另以 {@code limit} 为安全上限（计数之后新开的告警可能使行数略多于计数，但不超过上限）。
     * 调用方须已在写出之前完成计数与上限判断；本方法不判断上限、不抛 {@code EXPORT_TOO_LARGE}。
     *
     * @param actor    调用者（行级视图按其角色计算）；告警范围取自当前授权上下文
     * @param query    {@link AlarmService#prepare} 解析后的筛选
     * @param zone     时间列时区
     * @param csv      写出目标
     * @param limit    最多写出的数据行数
     * @param listener 每写出一行回调一次；可为 null
     * @param t        列名、状态与系统说明的语言（导出为请求语言，报表为报表语言）
     * @return 数据行数（不含表头）
     * @throws IOException 写出失败
     */
    public long writeRows(AuthPrincipal actor, AlarmService.AlarmQuery query, ZoneId zone, CsvWriter csv, int limit,
                          RowListener listener, Localized t) throws IOException {
        csv.row(header(t));
        long rows = 0;
        AlarmService.Cursor after = null;
        int size = chunkSize;
        for (int page = 1; rows < limit; page++) {
            List<AlarmView> chunk = alarms.page(actor, query, after, (int) Math.min(size, limit - rows));
            if (chunk.isEmpty()) {
                break;
            }
            Map<Long, Long> comments = events.countComments(chunk.stream().map(AlarmView::id).toList());
            for (AlarmView a : chunk) {
                csv.row(row(a, comments.getOrDefault(a.id(), 0L), zone, t));
                rows++;
                if (listener != null) {
                    listener.onRow(a);
                }
            }
            AlarmView last = chunk.getLast();
            after = new AlarmService.Cursor(last.openedAt(), last.id());
            IntConsumer hook = afterPage;
            if (hook != null) {
                hook.accept(page);
            }
            if (chunk.size() < size) {
                break;
            }
        }
        return rows;
    }

    /** 列头（spec 4.3）；V0.6-C 告警汇总报表复用。 */
    public static List<String> header(Localized t) {
        return t.list("csv.alarm.header");
    }

    /** 一条告警的 CSV 行（列顺序同 {@link #header}）；V0.6-C 告警汇总报表复用。 */
    public static List<String> row(AlarmView a, long comments, ZoneId zone, Localized t) {
        List<String> r = new ArrayList<>(COLUMNS);
        r.add(String.valueOf(a.id()));
        r.add(a.severity() == null ? null : AlarmMailContent.severity(a.severity(), t));
        r.add(state(a.state(), t));
        r.add(a.ruleName());
        r.add(type(a.ruleType(), t));
        r.add(a.productName());
        r.add(a.deviceKey());
        r.add(a.deviceName());
        r.add(a.siteName());
        r.add(ExportSupport.time(a.openedAt(), zone));
        r.add(t.stored(a.openValue()));
        r.add(t.stored(a.openMessage()));
        r.add(ExportSupport.time(a.recoveredAt(), zone));
        r.add(t.stored(a.recoverValue()));
        r.add("MANUAL".equals(a.recoverReason()) ? t.get("message.alarm.manualClose") : t.stored(a.recoverReason()));
        r.add(ExportSupport.time(a.ackedAt(), zone));
        r.add(a.ackedByName());
        r.add(a.ackNote());
        r.add(ExportSupport.time(a.closedAt(), zone));
        r.add(a.closedByName());
        r.add(assignee(a.assignee()));
        r.add(String.valueOf(comments));
        return r;
    }

    /** 告警状态名称；不认识的原样返回。 */
    private static String state(String s, Localized t) {
        return switch (s == null ? "" : s) {
            case "ACTIVE" -> t.get("csv.alarm.state.ACTIVE");
            case "UNACKED" -> t.get("csv.alarm.state.UNACKED");
            case "CLOSED" -> t.get("csv.alarm.state.CLOSED");
            default -> s;
        };
    }

    /** 规则类型名称；不认识的原样返回。 */
    private static String type(String s, Localized t) {
        return switch (s == null ? "" : s) {
            case "THRESHOLD" -> t.get("csv.alarm.type.THRESHOLD");
            case "OFFLINE" -> t.get("csv.alarm.type.OFFLINE");
            case "DAILY" -> t.get("csv.alarm.type.DAILY");
            default -> s;
        };
    }

    private static String assignee(UserRef u) {
        if (u == null) {
            return null;
        }
        return u.displayName() == null || u.displayName().isBlank() ? u.username() : u.displayName();
    }
}
