package dev.conduit.server.credential;

import dev.conduit.server.support.IntegrationTestBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V16 表结构的约束测试：secret_updated_at 回填、待生效三列同空同不空、每台设备至多一个进行中的轮换、
 * 轮换记录随设备级联删除、批量任务类型接受 ROTATE_SECRET。
 */
class ProvisioningSchemaIT extends IntegrationTestBase {

    @Autowired
    DataSource dataSource;

    @Autowired
    TransactionTemplate tx;

    private long deviceId(TestDevice device) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, device.deviceKey());
    }

    private void insertRotation(String id, TestDevice device, String state) {
        jdbc.update("insert into device_credential_rotation (id, tenant_id, device_id, state, created_by_name, expires_at) "
                        + "values (?, ?, ?, ?, '测试员', now() + interval '1 day')",
                id, device.tenantId(), deviceId(device), state);
    }

    @Test
    void secretUpdatedAtBackfilledFromCreatedAt() {
        String schema = "prov_upgrade_" + unique("s");
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).target("15").load().migrate();
            jdbc.update("update " + schema + ".device set created_at = timestamptz '2026-01-02 03:04:05+00' "
                    + "where device_key = 'xb-pv-001'");

            Flyway.configure().dataSource(dataSource).schemas(schema).load().migrate();

            assertThat(jdbc.queryForObject("select secret_updated_at from " + schema
                    + ".device where device_key = 'xb-pv-001'", OffsetDateTime.class))
                    .isAtSameInstantAs(OffsetDateTime.parse("2026-01-02T03:04:05Z"));
            assertThat(jdbc.queryForObject("select count(*) from " + schema
                    + ".device where secret_updated_at is distinct from created_at", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("select is_nullable from information_schema.columns "
                    + "where table_schema = ? and table_name = 'device' and column_name = 'secret_updated_at'",
                    String.class, schema)).isEqualTo("NO");
        } finally {
            jdbc.execute("drop schema if exists " + schema + " cascade");
        }
        // 新建设备不写该列时取当前时刻
        TestDevice fresh = createDevice(defaultTenantId(), "ENABLED");
        assertThat(jdbc.queryForObject("select secret_updated_at from device where device_key = ?",
                OffsetDateTime.class, fresh.deviceKey())).isNotNull();
    }

    @Test
    void pendingColumnsAllOrNothing() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");

        assertThatThrownBy(() -> jdbc.update("update device set pending_secret_hash = 'h' where device_key = ?",
                device.deviceKey())).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_device_pending_secret");
        assertThatThrownBy(() -> jdbc.update("update device set pending_secret_hash = 'h', pending_secret_salt = 's' "
                + "where device_key = ?", device.deviceKey())).isInstanceOf(DataIntegrityViolationException.class);

        jdbc.update("update device set pending_secret_hash = 'h', pending_secret_salt = 's', pending_rotation_id = 'r-x' "
                + "where device_key = ?", device.deviceKey());
        assertThatThrownBy(() -> jdbc.update("update device set pending_rotation_id = null where device_key = ?",
                device.deviceKey())).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("update device set pending_secret_hash = null, pending_secret_salt = null, pending_rotation_id = null "
                + "where device_key = ?", device.deviceKey());
    }

    @Test
    void onlyOneActiveRotationPerDevice() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        insertRotation(unique("r-"), device, "PENDING");

        assertThatThrownBy(() -> insertRotation(unique("r-"), device, "ACKED"))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 终态记录不受限制
        insertRotation(unique("r-"), device, "COMPLETED");
        insertRotation(unique("r-"), device, "SUPERSEDED");
        assertThatThrownBy(() -> insertRotation(unique("r-"), device, "BOGUS"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_device_credential_rotation_state");
    }

    @Test
    void rotationCascadesWithDevice() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        String id = unique("r-");
        insertRotation(id, device, "PENDING");

        jdbc.update("delete from device where device_key = ?", device.deviceKey());

        assertThat(jdbc.queryForObject("select count(*) from device_credential_rotation where id = ?",
                Integer.class, id)).isZero();
    }

    @Test
    void rotationRejectsCrossTenantDevice() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        long otherTenant = createTenant("rot-");

        assertThatThrownBy(() -> jdbc.update("insert into device_credential_rotation "
                        + "(id, tenant_id, device_id, state, expires_at) values (?, ?, ?, 'PENDING', now())",
                unique("r-"), otherTenant, deviceId(device)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void batchJobTypeAcceptsRotateSecret() {
        assertThat(jdbc.queryForObject("select pg_get_constraintdef(oid) from pg_constraint "
                + "where conname = 'ck_batch_job_type'", String.class))
                .contains("SET_DESIRED").contains("INVOKE_SERVICE").contains("ROTATE_SECRET");
        Long jobId = jdbc.queryForObject("select min(id) from batch_job", Long.class);
        assertThat(jobId).as("V15 演示任务").isNotNull();

        tx.executeWithoutResult(status -> {
            assertThat(jdbc.update("update batch_job set type = 'ROTATE_SECRET' where id = ?", jobId)).isOne();
            status.setRollbackOnly();
        });
        assertThatThrownBy(() -> jdbc.update("update batch_job set type = 'BOGUS' where id = ?", jobId))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void tombstoneKeyIsUnique() {
        String key = unique("dk");
        jdbc.update("insert into device_key_tombstone (device_key, tenant_id, retired_at) values (?, ?, now())",
                key, defaultTenantId());

        assertThatThrownBy(() -> jdbc.update("insert into device_key_tombstone (device_key, tenant_id) values (?, ?)",
                key, defaultTenantId())).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(jdbc.queryForObject("select deleted_at from device_key_tombstone where device_key = ?",
                OffsetDateTime.class, key)).isNotNull();
        jdbc.update("delete from device_key_tombstone where device_key = ?", key);
    }
}
