package dev.conduit.server.report;

import dev.conduit.server.web.Localized;
import dev.conduit.server.alarm.AlarmDtos.AlarmView;
import dev.conduit.server.alarm.AlarmService;
import dev.conduit.server.export.AlarmExporter;
import dev.conduit.server.export.CsvWriter;
import dev.conduit.server.export.ExportProperties;
import dev.conduit.server.report.ReportParams.AlarmSummaryParams;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 告警汇总报表（V0.6-C spec 3.1）：周期内开启（{@code opened_at ∈ [periodStart, periodEnd)}）、设备在计划范围内的告警，
 * 状态不限（等价于告警列表 {@code state=ALL&from&to} + 范围筛选），可按级别子集筛选。列与行完全复用 V0.6-B 告警导出
 * （{@link AlarmExporter#writeRows}），状态列为生成时刻的状态。先计数，超过 {@code conduit.export.max-rows} 记 TOO_LARGE。
 * 摘要在写行的同一遍中累计（{@link Tally}），不另查库。
 */
@Component
public class AlarmSummaryGenerator implements ReportGenerator {

    /** 摘要列出的设备数。 */
    static final int TOP_DEVICES = 10;

    private final AlarmService alarms;
    private final AlarmExporter exporter;
    private final ObjectMapper json;

    /** 行数上限，取自 {@code conduit.export.max-rows}；测试可调小（同包可见）。 */
    volatile int maxRows;

    public AlarmSummaryGenerator(AlarmService alarms, AlarmExporter exporter, ExportProperties export,
                                 ObjectMapper json) {
        this.alarms = alarms;
        this.exporter = exporter;
        this.json = json;
        this.maxRows = export.maxRows();
    }

    @Override
    public ReportType type() {
        return ReportType.ALARM_SUMMARY;
    }

    @Override
    public Generated generate(GenerationContext ctx, CsvWriter csv) throws IOException {
        AlarmSummaryParams params = (AlarmSummaryParams) ReportGenerator.params(json, ReportType.ALARM_SUMMARY,
                ctx.definition().params());
        AlarmService.AlarmQuery query = alarms.prepare(ctx.owner(), "ALL", params.severities(), null, null, null,
                ctx.run().getPeriodStart().toInstant().toEpochMilli(), ctx.run().getPeriodEnd().toInstant().toEpochMilli(),
                ctx.scope().scope(), null);
        int limit = maxRows;
        long total = alarms.count(query);
        if (total > limit) {
            throw new RowLimitException(total, limit);
        }
        Tally tally = new Tally();
        long rows = exporter.writeRows(ctx.owner(), query, ctx.zone(), csv, limit, tally, ctx.texts());
        return new Generated(rows, tally.summary(ctx.texts()));
    }

    /** 摘要累计器：按级别、按当前状态、按设备计数。 */
    static final class Tally implements AlarmExporter.RowListener {
        private final Map<String, Long> severities = new HashMap<>();
        private final Map<String, Long> states = new HashMap<>();
        private final Map<String, Long> perDevice = new HashMap<>();
        private final Map<String, String> deviceNames = new HashMap<>();

        @Override
        public void onRow(AlarmView a) {
            severities.merge(a.severity(), 1L, Long::sum);
            states.merge(a.state(), 1L, Long::sum);
            perDevice.merge(a.deviceKey(), 1L, Long::sum);
            deviceNames.putIfAbsent(a.deviceKey(), a.deviceName());
        }

        /**
         * 三段：「按级别：紧急 a 条，重要 b 条，次要 c 条」「按状态：活跃 x 条，待确认 y 条，已关闭 z 条」
         * 「告警最多的设备：」后接至多 10 行「设备名（Key）N 条」（条数倒序、同数按 Key 升序；没有告警时写「无」）。
         */
        String summary(Localized t) {
            StringBuilder s = new StringBuilder();
            s.append(t.get("summary.alarm.severities", n(severities, "CRITICAL"), n(severities, "MAJOR"),
                    n(severities, "MINOR"))).append('\n');
            s.append(t.get("summary.alarm.states", n(states, "ACTIVE"), n(states, "UNACKED"), n(states, "CLOSED")))
                    .append('\n');
            if (perDevice.isEmpty()) {
                return s.append(t.get("summary.alarm.none")).toString();
            }
            s.append(t.get("summary.alarm.top"));
            String top = perDevice.entrySet().stream()
                    .sorted(Comparator.<Map.Entry<String, Long>>comparingLong(Map.Entry::getValue).reversed()
                            .thenComparing(Map.Entry::getKey, Comparator.nullsLast(Comparator.naturalOrder())))
                    .limit(TOP_DEVICES)
                    .map(e -> t.get("summary.alarm.device", name(e.getKey()), e.getKey(), e.getValue()))
                    .collect(Collectors.joining("\n"));
            return s.append('\n').append(top).toString();
        }

        private String name(String key) {
            String name = deviceNames.get(key);
            return name == null || name.isBlank() ? key : name;
        }

        private static long n(Map<String, Long> m, String k) {
            return m.getOrDefault(k, 0L);
        }
    }
}
