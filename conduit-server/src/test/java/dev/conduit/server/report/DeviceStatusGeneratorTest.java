package dev.conduit.server.report;

import dev.conduit.server.web.TestErrorMessages;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceExportRow;
import dev.conduit.server.export.DeviceExporter.PresenceBatch;
import dev.conduit.server.presence.Presence;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 设备状态摘要（spec 3.2）：总数 / 启用 / 停用 / 退役 / 在线 / 离线，在线状态不可用时注明；写明生成时刻快照。 */
class DeviceStatusGeneratorTest {

    private static DeviceExportRow row(String key, String status) {
        DeviceExportRow r = new DeviceExportRow();
        r.setDeviceKey(key);
        r.setStatus(status);
        return r;
    }

    @Test
    void countsStatusAndPresence() {
        PresenceBatch batch = new PresenceBatch(Map.of(
                "a", new Presence(true, 1L, null, "direct"),
                "b", new Presence(false, 1L, null, "direct")), Map.of());
        DeviceStatusGenerator.Tally tally = new DeviceStatusGenerator.Tally();
        tally.onRow(row("a", Device.ENABLED), batch);
        tally.onRow(row("b", Device.ENABLED), batch);
        tally.onRow(row("c", Device.DISABLED), batch);
        tally.onRow(row("d", Device.RETIRED), batch);

        assertThat(tally.summary(TestErrorMessages.zh())).isEqualTo("""
                设备共 4 台：启用 2 台，停用 1 台，退役 1 台
                在线 1 台，离线 3 台
                以上为生成时刻快照，不是周期末的状态""".stripIndent());
    }

    @Test
    void presenceUnavailable() {
        DeviceStatusGenerator.Tally tally = new DeviceStatusGenerator.Tally();
        tally.onRow(row("a", Device.ENABLED), new PresenceBatch(Map.of("a", new Presence(true, 1L, null, null)),
                Map.of()));
        tally.onRow(row("b", Device.ENABLED), null);

        assertThat(tally.summary(TestErrorMessages.zh())).isEqualTo("""
                设备共 2 台：启用 2 台，停用 0 台，退役 0 台
                在线状态暂不可用
                以上为生成时刻快照，不是周期末的状态""".stripIndent());
    }
}
