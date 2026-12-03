package dev.conduit.server.batch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * read-only 授权模式（V0.4-A3 spec 7）：整个平台只读时，运行中的批量任务整体暂停为 PAUSED(PERMISSION)，不逐台跳过、不下发任何指令。
 * 只读模式下接口拒绝写入，任务直接写库创建。{@code @DirtiesContext}：上下文带着运行中的执行器。
 */
@SpringBootTest(properties = {
        "conduit.authorization.mode=read-only",
        "conduit.batch.executor.enabled=true",
        "conduit.batch.poll=200ms",
        "conduit.batch.tick=200ms",
        "conduit.batch.heartbeat=1s",
        "conduit.batch.lease=5s"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class BatchJobExecutionReadOnlyIT extends BatchExecutionSupport {

    @BeforeEach
    void setUp() throws Exception {
        setUpTenant();
    }

    @Test
    void readOnlyModePausesJob() {
        devices(4, "d", true);
        long id = insertJob("INVOKE_SERVICE", "{\"service\":\"setValve\",\"params\":{\"open\":true}}", userId(adminName));

        waitUntil("permission pause", () -> "PAUSED".equals(state(id)));
        assertThat(job(id).get("pause_reason")).isEqualTo("PERMISSION");
        assertThat(count(id, "pending_count")).isEqualTo(4);
        assertThat(items(id, "SKIPPED")).isZero();
        assertThat(commandsOf(id)).isZero();
        assertCountsConsistent(id);
    }
}
