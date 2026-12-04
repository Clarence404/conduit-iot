package dev.conduit.server.credential;

import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link ActiveRotations#end} 的集成测试：结束进行中的轮换并清空设备的待生效列，受租户过滤；归属不一致时记 WARN。 */
@ExtendWith(OutputCaptureExtension.class)
class ActiveRotationsIT extends IntegrationTestBase {

    @Autowired
    ActiveRotations rotations;

    @Autowired
    TransactionTemplate tx;

    private long deviceId(TestDevice device) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, device.deviceKey());
    }

    private String rotate(TestDevice device, String state) {
        String id = unique("r-");
        jdbc.update("insert into device_credential_rotation (id, tenant_id, device_id, state, expires_at) "
                + "values (?, ?, ?, ?, now() + interval '1 day')", id, device.tenantId(), deviceId(device), state);
        jdbc.update("update device set pending_secret_hash = 'h', pending_secret_salt = 's', pending_rotation_id = ? "
                + "where id = ?", id, deviceId(device));
        return id;
    }

    /** 按调用方约定：在设备所属租户的事务内先锁设备行，再结束轮换。 */
    private Optional<String> end(TestDevice device, String toState, String reason, OffsetDateTime at) {
        return TenantContext.callAs(device.tenantId(), () -> tx.execute(s -> {
            jdbc.queryForObject("select id from device where id = ? for update", Long.class, deviceId(device));
            return rotations.end(deviceId(device), toState, reason, at);
        }));
    }

    @Test
    void endsActiveRotationAndClearsPending() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        String id = rotate(device, "ACKED");
        OffsetDateTime at = OffsetDateTime.of(2026, 12, 4, 1, 2, 3, 0, ZoneOffset.UTC);

        assertThat(end(device, CredentialRotation.CANCELLED, CredentialRotation.REASON_RESET, at)).contains(id);

        Map<String, Object> row = jdbc.queryForMap(
                "select state, reason, completed_at from device_credential_rotation where id = ?", id);
        assertThat(row).containsEntry("state", "CANCELLED").containsEntry("reason", "RESET");
        assertThat(((java.sql.Timestamp) row.get("completed_at")).toInstant()).isEqualTo(at.toInstant());
        assertThat(jdbc.queryForObject("select pending_rotation_id from device where id = ?", String.class,
                deviceId(device))).isNull();
    }

    @Test
    void mismatchedPendingRotationIsLoggedAndCleared(CapturedOutput output) {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        String id = rotate(device, "PENDING");
        jdbc.update("update device set pending_rotation_id = 'r-other' where id = ?", deviceId(device));

        assertThat(end(device, CredentialRotation.CANCELLED, CredentialRotation.REASON_RESET, OffsetDateTime.now()))
                .contains(id);

        assertThat(output).contains("WARN").contains("r-other").contains(id);
        assertThat(jdbc.queryForObject("select pending_rotation_id from device where id = ?", String.class,
                deviceId(device))).isNull();
    }

    @Test
    void withoutActiveRotationReturnsEmptyAndLeavesFinishedRecords() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");
        String done = unique("r-");
        jdbc.update("insert into device_credential_rotation (id, tenant_id, device_id, state, expires_at) "
                + "values (?, ?, ?, 'COMPLETED', now())", done, device.tenantId(), deviceId(device));

        assertThat(end(device, CredentialRotation.CANCELLED, CredentialRotation.REASON_DISABLED,
                OffsetDateTime.now())).isEmpty();

        assertThat(jdbc.queryForObject("select state from device_credential_rotation where id = ?", String.class,
                done)).isEqualTo("COMPLETED");
    }

    @Test
    void otherTenantsRotationIsInvisible() {
        long otherTenant = createTenant("ar-");
        TestDevice device = createDevice(otherTenant, "ENABLED");
        String id = rotate(device, "PENDING");

        // 以默认租户身份结束其他租户设备的轮换：租户拦截器过滤，什么也不改
        Optional<String> ended = TenantContext.callAs(defaultTenantId(), () -> tx.execute(s ->
                rotations.end(deviceId(device), CredentialRotation.CANCELLED, CredentialRotation.REASON_RESET,
                        OffsetDateTime.now())));

        assertThat(ended).isEmpty();
        assertThat(jdbc.queryForObject("select state from device_credential_rotation where id = ?", String.class, id))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select pending_rotation_id from device where id = ?", String.class,
                deviceId(device))).isEqualTo(id);
    }

    @Test
    void rejectsNonTerminalTargetAndRequiresTransaction() {
        TestDevice device = createDevice(defaultTenantId(), "ENABLED");

        assertThatThrownBy(() -> end(device, CredentialRotation.ACKED, null, OffsetDateTime.now()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TenantContext.callAs(device.tenantId(), () -> rotations.end(deviceId(device),
                CredentialRotation.CANCELLED, CredentialRotation.REASON_RESET, OffsetDateTime.now())))
                .isInstanceOf(IllegalStateException.class);
    }
}
