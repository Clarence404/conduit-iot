package dev.conduit.server.ota;

import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V18 / V20 表结构的约束测试：只有暂存包可以没有版本、每台设备至多一个进行中的升级、块随包级联删除、删除包把升级引用置空（保留租户）、
 * 批量任务接受 UPGRADE_FIRMWARE 类型与 PACKAGE_DELETED 暂停原因、块的租户必须与包一致。
 */
class OtaSchemaIT extends IntegrationTestBase {

    @Autowired
    TransactionTemplate tx;

    private long deviceId(TestDevice device) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, device.deviceKey());
    }

    private long insertPackage(TestDevice device, String version) {
        return jdbc.queryForObject("""
                insert into ota_package (tenant_id, product_id, version, file_name, size_bytes, sha256, created_by_name)
                select tenant_id, id, ?, 'fw.bin', 3, repeat('a', 64), '测试员' from product where product_key = ?
                returning id
                """, Long.class, version, device.productKey());
    }

    private void insertUpgrade(String id, TestDevice device, Long packageId, String state) {
        jdbc.update("""
                insert into device_ota_upgrade (id, tenant_id, device_id, package_id, target_version, state, token_hash,
                                                created_by_name, notified_at, expires_at)
                values (?, ?, ?, ?, '1.0.0', ?, repeat('0', 64), '测试员', now(), now() + interval '1 hour')
                """, id, device.tenantId(), deviceId(device), packageId, state);
    }

    @Test
    void onlyOneActiveUpgradePerDevice() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        insertUpgrade(unique("u-"), device, null, "NOTIFIED");

        assertThatThrownBy(() -> insertUpgrade(unique("u-"), device, null, "IN_PROGRESS"))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 终态记录不受限制
        insertUpgrade(unique("u-"), device, null, "SUCCEEDED");
        insertUpgrade(unique("u-"), device, null, "TIMED_OUT");
        insertUpgrade(unique("u-"), device, null, "CANCELLED");
        assertThatThrownBy(() -> insertUpgrade(unique("u-"), device, null, "BOGUS"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_device_ota_upgrade_state");
        // 设备删除时升级记录级联删除
        long id = deviceId(device);
        jdbc.update("delete from device where device_key = ?", device.deviceKey());
        assertThat(jdbc.queryForObject("select count(*) from device_ota_upgrade where device_id = ?",
                Integer.class, id)).isZero();
    }

    @Test
    void chunksCascadeWithPackage() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        long pkg = insertPackage(device, "1.0.0");
        jdbc.update("insert into ota_package_chunk (tenant_id, package_id, seq, data) values (?, ?, 0, ?)",
                device.tenantId(), pkg, new byte[]{1, 2, 3});

        jdbc.update("delete from ota_package where id = ?", pkg);

        assertThat(jdbc.queryForObject("select count(*) from ota_package_chunk where package_id = ?",
                Integer.class, pkg)).isZero();
    }

    @Test
    void deletingPackageNullsUpgradeReference() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        long pkg = insertPackage(device, "1.0.0");
        String id = unique("u-");
        insertUpgrade(id, device, pkg, "SUCCEEDED");

        jdbc.update("delete from ota_package where id = ?", pkg);

        assertThat(jdbc.queryForObject("select package_id from device_ota_upgrade where id = ?", Long.class, id))
                .isNull();
        assertThat(jdbc.queryForObject("select tenant_id from device_ota_upgrade where id = ?", Long.class, id))
                .isEqualTo(device.tenantId());
        assertThat(jdbc.queryForObject("select target_version from device_ota_upgrade where id = ?", String.class,
                id)).isEqualTo("1.0.0");
    }

    @Test
    void upgradeCannotReferenceOtherTenantsPackage() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        TestDevice other = createDevice(createTenant("ota-"), "ENABLED");
        long foreignPkg = insertPackage(other, "1.0.0");

        assertThatThrownBy(() -> insertUpgrade(unique("u-"), device, foreignPkg, "NOTIFIED"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void duplicateVersionPerProductRejected() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        insertPackage(device, "1.0.0");

        assertThatThrownBy(() -> insertPackage(device, "1.0.0"))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
    }

    /** V20：已有包默认 READY；只有 STAGED 包可以没有版本，状态只能是两种之一。 */
    @Test
    void onlyStagedPackageMayLackVersion() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        long ready = insertPackage(device, "1.0.0");
        assertThat(jdbc.queryForObject("select state from ota_package where id = ?", String.class, ready))
                .isEqualTo("READY");

        assertThatThrownBy(() -> insertPackage(device, null)).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("""
                insert into ota_package (tenant_id, product_id, file_name, size_bytes, sha256, state)
                select tenant_id, id, 'a.bin', 1, repeat('a', 64), 'STAGED' from product where product_key = ?
                """, device.productKey());
        jdbc.update("""
                insert into ota_package (tenant_id, product_id, file_name, size_bytes, sha256, state)
                select tenant_id, id, 'b.bin', 1, repeat('a', 64), 'STAGED' from product where product_key = ?
                """, device.productKey());
        assertThatThrownBy(() -> jdbc.update("update ota_package set state = 'OTHER' where id = ?", ready))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void batchJobAcceptsUpgradeFirmwareAndPackageDeletedPause() {
        String def = jdbc.queryForObject("select pg_get_constraintdef(oid) from pg_constraint "
                + "where conname = 'ck_batch_job_type'", String.class);
        assertThat(def).contains("SET_DESIRED").contains("INVOKE_SERVICE").contains("ROTATE_SECRET")
                .contains("UPGRADE_FIRMWARE");
        String pause = jdbc.queryForObject("select pg_get_constraintdef(oid) from pg_constraint "
                + "where conname = 'ck_batch_job_pause_reason'", String.class);
        assertThat(pause).contains("MANUAL").contains("CANARY").contains("THRESHOLD").contains("PERMISSION")
                .contains("PACKAGE_DELETED");
        Long jobId = jdbc.queryForObject("select min(id) from batch_job", Long.class);
        assertThat(jobId).as("V15 演示任务").isNotNull();

        tx.executeWithoutResult(status -> {
            assertThat(jdbc.update("update batch_job set type = 'UPGRADE_FIRMWARE' where id = ?", jobId)).isOne();
            assertThat(jdbc.update("update batch_job set state = 'PAUSED', pause_reason = 'PACKAGE_DELETED' "
                    + "where id = ?", jobId)).isOne();
            status.setRollbackOnly();
        });
        assertThatThrownBy(() -> jdbc.update("update batch_job set type = 'BOGUS' where id = ?", jobId))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("update batch_job set pause_reason = 'BOGUS' where id = ?", jobId))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void chunkTenantMustMatchPackage() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        long pkg = insertPackage(device, "1.0.0");
        long otherTenant = createTenant("ota-");

        assertThatThrownBy(() -> jdbc.update(
                "insert into ota_package_chunk (tenant_id, package_id, seq, data) values (?, ?, 0, ?)",
                otherTenant, pkg, new byte[]{1}))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void deviceHasFirmwareColumns() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        assertThat(jdbc.queryForObject("select firmware_version from device where device_key = ?", String.class,
                device.deviceKey())).isNull();
        jdbc.update("update device set firmware_version = '1.0.0', firmware_changed_at = now() where device_key = ?",
                device.deviceKey());
        assertThat(jdbc.queryForObject("select firmware_version from device where device_key = ?", String.class,
                device.deviceKey())).isEqualTo("1.0.0");
    }
}
