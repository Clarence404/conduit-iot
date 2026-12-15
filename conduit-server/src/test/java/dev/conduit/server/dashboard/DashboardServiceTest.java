package dev.conduit.server.dashboard;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 仪表盘复制的默认名称（V0.6-A spec 5.4）：「原名 副本」，重名追加序号，先截断原名使结果不超过 64 字。 */
class DashboardServiceTest {

    @Test
    void copyNameAddsSuffixAndTruncates() {
        assertThat(DashboardService.copyName("光伏总览", Set.of())).isEqualTo("光伏总览 副本");
        assertThat(DashboardService.copyName("光伏总览", Set.of("光伏总览 副本"))).isEqualTo("光伏总览 副本 2");

        // 63 字原名：「 副本」3 字，原名截到 61 字；已有「X 副本」「X 副本 2」时得「 副本 3」，原名截到 59 字
        String base = "长".repeat(63);
        String x = "长".repeat(61);
        assertThat(DashboardService.copyName(base, Set.of())).isEqualTo(x + " 副本").hasSize(64);
        String third = DashboardService.copyName(base, Set.of(x + " 副本", "长".repeat(59) + " 副本 2"));
        assertThat(third).isEqualTo("长".repeat(59) + " 副本 3");
        assertThat(third.codePointCount(0, third.length())).isEqualTo(64);

        // 按 Unicode 字符计（代理对不被截半）
        String emoji = "😀".repeat(63);
        String copied = DashboardService.copyName(emoji, Set.of());
        assertThat(copied.codePointCount(0, copied.length())).isEqualTo(64);
        assertThat(copied).startsWith("😀".repeat(61)).endsWith(" 副本");
    }
}
