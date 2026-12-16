package dev.conduit.server.export;

import dev.conduit.server.alarm.AlarmDtos.AlarmView;
import dev.conduit.server.alarm.AlarmDtos.UserRef;
import dev.conduit.server.alarm.AlarmEventMapper;
import dev.conduit.server.alarm.AlarmService;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.organization.OrganizationScope;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 告警 CSV 导出（V0.6-B spec 4.3）：与告警列表同一筛选（{@link AlarmService#count} / {@link AlarmService#chunk}），
 * 先计数，超过 {@code conduit.export.max-rows} 整次拒绝；再按列表顺序每 1,000 条一页查询、逐页写出。
 * 评论数每页一次 GROUP BY；指派人写显示名，没有显示名写用户名。级别、状态、规则类型写中文，恢复原因 MANUAL 写「手工关闭」。
 */
@Component
public class AlarmExporter {

    /** 列头（spec 4.3 原样）。 */
    static final List<String> HEADER = List.of("告警ID", "级别", "状态", "规则", "规则类型", "产品", "设备Key", "设备", "站点",
            "开启时刻", "开启值", "开启说明", "恢复时刻", "恢复值", "恢复原因", "确认时刻", "确认人", "确认备注", "关闭时刻", "关闭人",
            "指派人", "评论数");
    static final int CHUNK = 1000;

    private static final Map<String, String> SEVERITY = Map.of("CRITICAL", "紧急", "MAJOR", "重要", "MINOR", "次要");
    private static final Map<String, String> STATE = Map.of("ACTIVE", "活跃", "UNACKED", "待确认", "CLOSED", "已关闭");
    private static final Map<String, String> TYPE = Map.of("THRESHOLD", "阈值持续", "OFFLINE", "离线超时", "DAILY", "按日累计");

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

    public AlarmExporter(AlarmService alarms, AlarmEventMapper events, ExportProperties properties, Clock clock) {
        this.alarms = alarms;
        this.events = events;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * 导出调用者可见、符合筛选的告警。
     *
     * @throws dev.conduit.server.web.ApiException 400 筛选参数非法、400 {@code EXPORT_TOO_LARGE}（都在写出之前）
     */
    public void export(AuthPrincipal actor, Filter f, ZoneId zone, HttpServletResponse response) {
        long started = System.nanoTime();
        long total = alarms.count(actor, f.state(), f.severity(), f.type(), f.productKey(), f.deviceKey(), f.from(),
                f.to(), f.scope(), f.assignee());
        if (total > properties.maxRows()) {
            throw ExportSupport.tooLarge(total, properties.maxRows());
        }
        ExportSupport.attachment(response, "告警", clock.instant(), zone);
        ExportSupport.write(response, "alarm", actor.username(), started, csv -> {
            csv.row(HEADER);
            long rows = 0;
            // 页数按计数确定，期间新增的告警最多使末页少一些或多一些，不会无限翻页
            for (int page = 1; rows < total; page++) {
                List<AlarmView> chunk = alarms.chunk(actor, f.state(), f.severity(), f.type(), f.productKey(),
                        f.deviceKey(), f.from(), f.to(), f.scope(), f.assignee(), page, CHUNK);
                if (chunk.isEmpty()) {
                    break;
                }
                Map<Long, Long> comments = events.countComments(chunk.stream().map(AlarmView::id).toList());
                for (AlarmView a : chunk) {
                    csv.row(row(a, comments.getOrDefault(a.id(), 0L), zone));
                    rows++;
                }
                if (chunk.size() < CHUNK) {
                    break;
                }
            }
            return rows;
        });
    }

    /** 一条告警的 CSV 行（列顺序同 {@link #HEADER}）。 */
    static List<String> row(AlarmView a, long comments, ZoneId zone) {
        List<String> r = new ArrayList<>(HEADER.size());
        r.add(String.valueOf(a.id()));
        r.add(SEVERITY.getOrDefault(a.severity(), a.severity()));
        r.add(STATE.getOrDefault(a.state(), a.state()));
        r.add(a.ruleName());
        r.add(TYPE.getOrDefault(a.ruleType(), a.ruleType()));
        r.add(a.productName());
        r.add(a.deviceKey());
        r.add(a.deviceName());
        r.add(a.siteName());
        r.add(ExportSupport.time(a.openedAt(), zone));
        r.add(a.openValue());
        r.add(a.openMessage());
        r.add(ExportSupport.time(a.recoveredAt(), zone));
        r.add(a.recoverValue());
        r.add("MANUAL".equals(a.recoverReason()) ? "手工关闭" : a.recoverReason());
        r.add(ExportSupport.time(a.ackedAt(), zone));
        r.add(a.ackedByName());
        r.add(a.ackNote());
        r.add(ExportSupport.time(a.closedAt(), zone));
        r.add(a.closedByName());
        r.add(assignee(a.assignee()));
        r.add(String.valueOf(comments));
        return r;
    }

    private static String assignee(UserRef u) {
        if (u == null) {
            return null;
        }
        return u.displayName() == null || u.displayName().isBlank() ? u.username() : u.displayName();
    }
}
