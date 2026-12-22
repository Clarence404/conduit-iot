package dev.conduit.server.report;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 报表计划配置 conduit.report.*（V0.6-C spec 5.7）：缺省值与启动校验。 */
class ReportPropertiesTest {

    private static ReportProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bindOrCreate("conduit.report", ReportProperties.class);
    }

    @Test
    void defaults() {
        ReportProperties p = bind(Map.of());
        assertThat(p.schedulePoll()).isEqualTo(Duration.ofSeconds(30));
        assertThat(p.runPoll()).isEqualTo(Duration.ofSeconds(5));
        assertThat(p.lease()).isEqualTo(Duration.ofMinutes(10));
        assertThat(p.retention()).isEqualTo(Duration.ofDays(90));
        assertThat(p.maxContentBytes()).isEqualTo(DataSize.ofMegabytes(20));
        assertThat(p.maxAttachmentBytes()).isEqualTo(DataSize.ofMegabytes(10));
        assertThat(p.sendMaxAge()).isEqualTo(Duration.ofHours(48));
        assertThat(p.executor().enabled()).isTrue();
    }

    @Test
    void executorCanBeDisabled() {
        assertThat(bind(Map.of("conduit.report.executor.enabled", "false")).executor().enabled()).isFalse();
    }

    @Test
    void zeroLeaseFails() {
        assertThatThrownBy(() -> bind(Map.of("conduit.report.lease", "0s")))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nonPositiveValuesFail() {
        for (String key : new String[]{"schedule-poll", "run-poll", "retention", "send-max-age",
                "max-content-bytes", "max-attachment-bytes"}) {
            assertThatThrownBy(() -> bind(Map.of("conduit.report." + key, "0")))
                    .as(key).hasRootCauseInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void attachmentLargerThanContentFails() {
        assertThatThrownBy(() -> bind(Map.of("conduit.report.max-attachment-bytes", "21MB")))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThat(bind(Map.of("conduit.report.max-attachment-bytes", "20MB")).maxAttachmentBytes())
                .isEqualTo(DataSize.ofMegabytes(20));
    }
}
