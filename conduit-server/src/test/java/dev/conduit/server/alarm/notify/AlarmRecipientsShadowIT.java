package dev.conduit.server.alarm.notify;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * shadow 授权模式（缺省）下的告警邮件收件人（V0.5-B spec 5.3、8）：租户内启用、已填邮箱、开关打开的用户一律收到；
 * 停用、关开关、没填邮箱与其他租户的用户不收。
 */
class AlarmRecipientsShadowIT extends IntegrationTestBase {

    @Autowired
    AlarmRecipients recipients;

    private String user(long tenant, String role, String email) {
        String username = createUser(tenant, role, false);
        jdbc.update("update app_user set email = ? where username = ?", email, username);
        return username;
    }

    @Test
    void shadowModeAllTenantUsersWithEmailReceive() {
        long tenant = createTenant("ars-");
        long other = createTenant("ars-");
        TestDevice d = createDevice(tenant, "ENABLED");
        long deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
        user(tenant, Roles.TENANT_VIEWER, "viewer@example.test");
        user(tenant, Roles.TENANT_ADMIN, "admin@example.test");
        String disabled = user(tenant, Roles.TENANT_VIEWER, "disabled@example.test");
        jdbc.update("update app_user set status = 'DISABLED' where username = ?", disabled);
        String optedOut = user(tenant, Roles.TENANT_VIEWER, "opted-out@example.test");
        jdbc.update("update app_user set alarm_email_enabled = false where username = ?", optedOut);
        user(tenant, Roles.TENANT_VIEWER, null);
        user(other, Roles.TENANT_ADMIN, "other-tenant@example.test");

        assertThat(recipients.emails(tenant, deviceId, List.of("Viewer@Example.test", "ops@example.test"), null))
                .extracting(AlarmRecipients.Recipient::email)
                .containsExactlyInAnyOrder("viewer@example.test", "admin@example.test", "ops@example.test");
    }
}
