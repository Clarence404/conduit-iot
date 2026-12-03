package dev.conduit.server.batch;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.command.CommandDtos.IssueCommandRequest;
import dev.conduit.server.command.CommandService;
import dev.conduit.server.command.IssueOutcome;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.shadow.ShadowDtos.PatchDesiredRequest;
import dev.conduit.server.shadow.ShadowDtos.ShadowBatchOutcome;
import dev.conduit.server.shadow.ShadowService;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V0.4-A3 Task 1：V15 迁移与 A1 / A2 的批量入口在真实数据库上的表现。
 * <ul>
 *   <li>{@code device_command.created_by_name} 能存 64 字符的「用户名（批量 #id）」，{@code batch_job_id} 可按任务查回；</li>
 *   <li>影子期望值条目带 {@code batchJobId} 往返，单设备修改写出的 JSON 不含该字段；</li>
 *   <li>{@code batch_job_item} 的设备外键在设备删除时只置空 {@code device_id}，保留 {@code tenant_id} 与 {@code device_key}；</li>
 *   <li>状态 CHECK 约束拒绝非法值。</li>
 * </ul>
 */
class BatchHooksIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    CommandService commands;

    @Autowired
    ShadowService shadows;

    @Autowired
    PresenceStore presence;

    private long productId(String productKey) {
        return jdbc.queryForObject("select id from product where product_key = ?", Long.class, productKey);
    }

    private long deviceId(String deviceKey) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, deviceKey);
    }

    /** 直接写库建一个 RUNNING 任务（只填必填列），返回 id。 */
    private long insertJob(TestDevice d, String type) {
        return jdbc.queryForObject("""
                insert into batch_job (tenant_id, name, type, product_id, product_key, payload, total, pending_count,
                                       deadline, tracking_until, state, run_as_user_id, created_by, created_by_name)
                values (?, '测试批量任务', ?, ?, ?, '{}'::jsonb, 1, 1, now() + interval '1 hour',
                        now() + interval '70 minutes', 'RUNNING', 1, 1, 'admin')
                returning id
                """, Long.class, d.tenantId(), type, productId(d.productKey()), d.productKey());
    }

    @Test
    void issueForBatchStoresLongLabelAndBatchJobId() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        jdbc.update("insert into product_service (tenant_id, product_id, identifier, name, input_params, timeout_seconds) "
                        + "select tenant_id, id, 'selfTest', '自检', '[]'::jsonb, 10 from product where product_key = ?",
                d.productKey());
        presence.apply(d.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        long jobId = insertJob(d, "INVOKE_SERVICE");
        String longName = "u".repeat(60);
        BatchContext ctx = new BatchContext(jobId, new AuthPrincipal(1L, d.tenantId(), longName, "TENANT_ADMIN"));

        IssueOutcome out = TenantContext.callAs(d.tenantId(), () -> commands.issueForBatch(ctx, d.deviceKey(),
                new IssueCommandRequest("selfTest", JSON.createObjectNode())));

        assertThat(out.kind()).isEqualTo(IssueOutcome.Kind.ISSUED);
        List<String> ids = jdbc.queryForList("select id from device_command where batch_job_id = ?", String.class,
                jobId);
        assertThat(ids).containsExactly(out.commandId());
        String name = jdbc.queryForObject("select created_by_name from device_command where id = ?", String.class,
                out.commandId());
        assertThat(name).hasSize(64).endsWith("（批量 #" + jobId + "）");
        assertThat(name).isEqualTo(ctx.operatorLabel());
    }

    @Test
    void createdByNameAccepts64Chars() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        String name = "n".repeat(64);
        jdbc.update("""
                insert into device_command (id, tenant_id, device_id, device_key, product_key, service, status,
                                            created_by_name, expires_at, batch_job_id)
                values ('c-01JD3K00000000000000000064', ?, ?, ?, ?, 'x', 'PENDING', ?, now(), 77)
                """, d.tenantId(), deviceId(d.deviceKey()), d.deviceKey(), d.productKey(), name);
        assertThat(jdbc.queryForObject("select created_by_name from device_command where batch_job_id = 77",
                String.class)).isEqualTo(name);
    }

    @Test
    void patchForBatchRoundTripsBatchJobIdAndSingleOmitsIt() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        insertProperty(d.productKey(), "powerLimit", "有功限值", "INT", "%", 0.0, 100.0, null, null);
        insertProperty(d.productKey(), "mode", "模式", "TEXT", null, null, null, null, null);
        jdbc.update("update product_property set writable = true where product_id = ?", productId(d.productKey()));
        long jobId = insertJob(d, "SET_DESIRED");
        AuthPrincipal admin = new AuthPrincipal(1L, d.tenantId(), "admin", "TENANT_ADMIN");

        var single = JSON.readTree("{\"mode\":\"eco\"}");
        var batch = JSON.readTree("{\"powerLimit\":80}");
        TenantContext.runAs(d.tenantId(), () -> shadows.patchDesired(admin, d.deviceKey(),
                new PatchDesiredRequest(single, null)));
        ShadowBatchOutcome out = TenantContext.callAs(d.tenantId(), () -> shadows.patchDesiredForBatch(
                new BatchContext(jobId, admin), d.deviceKey(), batch));

        assertThat(out.version()).isEqualTo(2);
        assertThat(out.online()).isFalse();
        String desired = jdbc.queryForObject("select desired::text from device_shadow where device_id = ?",
                String.class, deviceId(d.deviceKey()));
        var doc = JSON.readTree(desired);
        assertThat(doc.get("powerLimit").get("batchJobId").asLong()).isEqualTo(jobId);
        assertThat(doc.get("powerLimit").get("updatedBy").asText()).isEqualTo("admin（批量 #" + jobId + "）");
        assertThat(doc.get("mode").has("batchJobId")).isFalse();
    }

    @Test
    void deletingDeviceKeepsItemWithNullDeviceId() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        long jobId = insertJob(d, "SET_DESIRED");
        long devId = deviceId(d.deviceKey());
        jdbc.update("insert into batch_job_item (job_id, tenant_id, device_id, device_key, seq, state) "
                + "values (?, ?, ?, ?, 0, 'PENDING')", jobId, d.tenantId(), devId, d.deviceKey());

        jdbc.update("delete from device where id = ?", devId);

        var row = jdbc.queryForMap("select tenant_id, device_id, device_key from batch_job_item where job_id = ?",
                jobId);
        assertThat(row.get("device_id")).isNull();
        assertThat(((Number) row.get("tenant_id")).longValue()).isEqualTo(d.tenantId());
        assertThat(row.get("device_key")).isEqualTo(d.deviceKey());
    }

    @Test
    void checkConstraintsRejectUnknownStates() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        long jobId = insertJob(d, "SET_DESIRED");
        assertThatThrownBy(() -> jdbc.update("update batch_job set state = 'DONE' where id = ?", jobId))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("update batch_job set state = 'PAUSED' where id = ?", jobId))
                .as("PAUSED requires pause_reason").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("insert into batch_job_item (job_id, tenant_id, device_key, seq, state) "
                + "values (?, ?, 'x', 0, 'WAITING')", jobId, d.tenantId()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
