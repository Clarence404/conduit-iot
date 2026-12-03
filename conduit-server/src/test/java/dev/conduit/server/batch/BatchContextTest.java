package dev.conduit.server.batch;

import dev.conduit.server.auth.AuthPrincipal;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link BatchContext#operatorLabel()}：格式「用户名（批量 #id）」，超过 64 字符时截短用户名、保留完整后缀。 */
class BatchContextTest {

    private static BatchContext ctx(String username, long jobId) {
        return new BatchContext(jobId, new AuthPrincipal(1L, 1L, username, "TENANT_ADMIN"));
    }

    @Test
    void shortNameIsKeptWhole() {
        assertThat(ctx("ops-admin", 42).operatorLabel()).isEqualTo("ops-admin（批量 #42）");
    }

    @Test
    void longNameIsTruncatedToFit64() {
        String label = ctx("u".repeat(64), 9_223_372_036_854_775_807L).operatorLabel();
        assertThat(label).hasSize(64).endsWith("（批量 #9223372036854775807）").startsWith("uuu");
    }

    @Test
    void truncationDoesNotSplitSurrogatePair() {
        String suffix = "（批量 #1）";
        int room = 64 - suffix.length();
        // 让第 room 个字符恰好落在一个代理对的后半
        String name = "a".repeat(room - 1) + "😀" + "bbb";
        String label = ctx(name, 1).operatorLabel();
        assertThat(label).isEqualTo("a".repeat(room - 1) + suffix);
    }
}
