package dev.conduit.server.authorization;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 内置角色权限目录的单元测试：V0.5-B 新增的告警与规则权限点在各内置角色上的分布。 */
class PermissionCatalogTest {

    private static boolean has(String role, String permission) {
        return PermissionCatalog.ROLES.get(role).permissions().contains(permission);
    }

    @Test
    void alarmPermissionsPerBuiltinRole() {
        assertThat(PermissionCatalog.ALL).contains("alarm.read", "alarm.ack", "rule.manage");
        // VIEWER 只有 alarm.read
        assertThat(has("VIEWER", "alarm.read")).isTrue();
        assertThat(has("VIEWER", "alarm.ack")).isFalse();
        assertThat(has("VIEWER", "rule.manage")).isFalse();
        // OPERATOR 有 alarm.ack，无 rule.manage
        assertThat(has("OPERATOR", "alarm.read")).isTrue();
        assertThat(has("OPERATOR", "alarm.ack")).isTrue();
        assertThat(has("OPERATOR", "rule.manage")).isFalse();
        // PROJECT_ADMIN 三者都有
        assertThat(has("PROJECT_ADMIN", "alarm.read")).isTrue();
        assertThat(has("PROJECT_ADMIN", "alarm.ack")).isTrue();
        assertThat(has("PROJECT_ADMIN", "rule.manage")).isTrue();
        // 管理员与所有者随 ALL 获得
        for (String role : new String[]{"TENANT_ADMIN", "TENANT_OWNER"}) {
            assertThat(has(role, "alarm.read") && has(role, "alarm.ack") && has(role, "rule.manage")).isTrue();
        }
    }

    @Test
    void apiKeyManageOnlyForTenantOwnerAndAdmin() {
        assertThat(PermissionCatalog.ALL).contains("apikey.manage");
        assertThat(has("TENANT_OWNER", "apikey.manage")).isTrue();
        assertThat(has("TENANT_ADMIN", "apikey.manage")).isTrue();
        assertThat(has("PROJECT_ADMIN", "apikey.manage")).isFalse();
        assertThat(has("OPERATOR", "apikey.manage")).isFalse();
        assertThat(has("VIEWER", "apikey.manage")).isFalse();
    }

    @Test
    void pushManageOnlyForTenantAdmins() {
        assertThat(has("TENANT_OWNER", "config.transfer")).isTrue();
        assertThat(has("TENANT_ADMIN", "config.transfer")).isTrue();
        assertThat(has("PROJECT_ADMIN", "config.transfer")).isFalse();
        assertThat(has("VIEWER", "config.transfer")).isFalse();
        assertThat(PermissionCatalog.ALL).contains("push.manage");
        assertThat(has("TENANT_OWNER", "push.manage")).isTrue();
        assertThat(has("TENANT_ADMIN", "push.manage")).isTrue();
        assertThat(has("PROJECT_ADMIN", "push.manage")).isFalse();
        assertThat(has("OPERATOR", "push.manage")).isFalse();
        assertThat(has("VIEWER", "push.manage")).isFalse();
    }
}
