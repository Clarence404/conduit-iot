package dev.conduit.server.report;

import dev.conduit.server.web.Localized;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceExportRow;
import dev.conduit.server.device.DeviceFilter;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.device.DeviceService.ExportIds;
import dev.conduit.server.device.DeviceSort;
import dev.conduit.server.export.CsvWriter;
import dev.conduit.server.export.DeviceExporter;
import dev.conduit.server.export.DeviceExporter.PresenceBatch;
import dev.conduit.server.export.DeviceExporter.PresenceMode;
import dev.conduit.server.export.ExportProperties;
import dev.conduit.server.presence.Presence;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 设备状态报表（V0.6-C spec 3.2）：计划范围内负责人有 {@code device.read} 的全部设备（含停用、退役），等价于设备导出只带范围、
 * 缺省排序；列与行复用 V0.6-B 设备导出（{@link DeviceExporter#writeRows}）。<b>是生成时刻的快照</b>，不是周期末的状态。
 * 在线状态按 {@link PresenceMode#READ_OR_SKIP} 读：Redis 不可用时在线 / 最近上报两列为空、摘要写「在线状态暂不可用」，
 * 运行照常成功。摘要在写行的同一遍中累计，不调用 {@code DeviceStats.scope}（它有 2 万台上限且会再读一遍 Redis）。
 */
@Component
public class DeviceStatusGenerator implements ReportGenerator {

    private static final DeviceFilter NO_FILTER = DeviceFilter.parse(null, null, null, null, null, null, null, null, null);

    private final DeviceService devices;
    private final DeviceExporter exporter;

    /** 行数上限，取自 {@code conduit.export.max-rows}；测试可调小（同包可见）。 */
    volatile int maxRows;

    public DeviceStatusGenerator(DeviceService devices, DeviceExporter exporter, ExportProperties export) {
        this.devices = devices;
        this.exporter = exporter;
        this.maxRows = export.maxRows();
    }

    @Override
    public ReportType type() {
        return ReportType.DEVICE_STATUS;
    }

    @Override
    public Generated generate(GenerationContext ctx, CsvWriter csv) throws IOException {
        int limit = maxRows;
        ExportIds ids = devices.exportIds(NO_FILTER, ctx.scope().scope(), DeviceSort.ID_DESC, limit);
        if (ids.total() > limit) {
            throw new RowLimitException(ids.total(), limit);
        }
        Tally tally = new Tally();
        long rows = exporter.writeRows(ids, ctx.zone(), csv, PresenceMode.READ_OR_SKIP, tally, ctx.texts());
        return new Generated(rows, tally.summary(ctx.texts()));
    }

    /** 摘要累计器：按状态与在线计数；任一批在线状态不可用即整体视为不可用。 */
    static final class Tally implements DeviceExporter.RowListener {
        private long total;
        private long enabled;
        private long disabled;
        private long retired;
        private long online;
        private boolean presenceUnavailable;

        @Override
        public void onRow(DeviceExportRow device, PresenceBatch presence) {
            total++;
            switch (String.valueOf(device.getStatus())) {
                case Device.ENABLED -> enabled++;
                case Device.DISABLED -> disabled++;
                case Device.RETIRED -> retired++;
                default -> { }
            }
            if (presence == null) {
                presenceUnavailable = true;
                return;
            }
            Presence p = presence.presence().get(device.getDeviceKey());
            if (p != null && p.online()) {
                online++;
            }
        }

        /** 三行：总数与按状态台数；在线 / 离线台数（或「在线状态暂不可用」）；生成时刻快照的说明。 */
        String summary(Localized t) {
            String presenceLine = presenceUnavailable ? t.get("summary.device.presenceUnavailable")
                    : t.get("summary.device.presence", online, total - online);
            return t.get("summary.device.total", total, enabled, disabled, retired) + "\n" + presenceLine + "\n"
                    + t.get("summary.device.snapshot");
        }
    }
}
