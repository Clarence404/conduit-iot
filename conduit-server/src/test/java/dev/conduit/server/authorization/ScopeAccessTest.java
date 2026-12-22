package dev.conduit.server.authorization;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link ScopeAccess} 的范围判断：租户级 / 项目级 / 站点级持有、只读模式、无上下文放行与临时换权限码。 */
class ScopeAccessTest {

    private static final String P = "device.read";
    private static final String W = "device.manage";

    @AfterEach
    void clear() {
        AuthorizationContext.clear();
    }

    private static AuthorizedScope scope(boolean writable, AuthorizedScope.Grant... grants) {
        return new AuthorizedScope(1L, List.of(grants), writable);
    }

    private static AuthorizedScope.Grant project(long project, String... permissions) {
        return new AuthorizedScope.Grant("R", "PROJECT", project, null, Set.of(permissions));
    }

    private static AuthorizedScope.Grant site(long project, long site, String... permissions) {
        return new AuthorizedScope.Grant("R", "SITE", project, site, Set.of(permissions));
    }

    private static AuthorizedScope.Grant tenant(String... permissions) {
        return new AuthorizedScope.Grant("R", "TENANT", null, null, Set.of(permissions));
    }

    @Test
    void tenantScopeNeedsTenantGrant() {
        AuthorizedScope projectOnly = scope(true, project(10, P));
        assertThat(ScopeAccess.allows(projectOnly, P, null, null)).isFalse();
        assertThat(ScopeAccess.allows(scope(true, tenant(P)), P, null, null)).isTrue();
    }

    @Test
    void siteGrantCoversSiteNotItsProject() {
        AuthorizedScope s = scope(true, site(10, 20, P));
        assertThat(ScopeAccess.allows(s, P, 10L, 20L)).isTrue();
        assertThat(ScopeAccess.allows(s, P, 10L, null)).isFalse();
        assertThat(ScopeAccess.allows(s, P, 10L, 21L)).isFalse();
    }

    @Test
    void projectGrantCoversItsSites() {
        AuthorizedScope s = scope(true, project(10, P));
        assertThat(ScopeAccess.allows(s, P, 10L, null)).isTrue();
        assertThat(ScopeAccess.allows(s, P, 10L, 20L)).isTrue();
        assertThat(ScopeAccess.allows(s, P, 11L, null)).isFalse();
        ScopeAccess.Grants grants = ScopeAccess.grants(scope(true, project(10, P), site(11, 21, P), site(12, 22, W)), P);
        assertThat(grants.projects()).containsExactly(10L);
        assertThat(grants.sites()).containsExactly(21L);
        assertThat(grants.empty()).isFalse();
        assertThat(ScopeAccess.grants(scope(true, tenant(P)), P).empty()).isTrue();
    }

    @Test
    void readOnlyModeDeniesWrite() {
        AuthorizedScope readOnly = scope(false, tenant(P, W));
        assertThat(ScopeAccess.allows(readOnly, P, null, null)).isTrue();
        assertThat(ScopeAccess.allows(readOnly, W, null, null)).isFalse();
        assertThat(ScopeAccess.allows(readOnly, W, 10L, null)).isFalse();
    }

    /** V0.6-C：holds 不看 writable（只读模式下报表负责人仍持有 report.manage），范围匹配同 allows。 */
    @Test
    void holdsIgnoresWritable() {
        String manage = "report.manage";
        AuthorizedScope readOnly = scope(false, tenant(manage));
        assertThat(ScopeAccess.allows(readOnly, manage, null, null)).isFalse();
        assertThat(ScopeAccess.holds(readOnly, manage, null, null)).isTrue();
        assertThat(ScopeAccess.holds(readOnly, manage, 10L, 20L)).isTrue();

        AuthorizedScope siteOnly = scope(false, site(10, 20, manage));
        assertThat(ScopeAccess.holds(siteOnly, manage, null, null)).isFalse();
        assertThat(ScopeAccess.holds(siteOnly, manage, 10L, null)).isFalse();
        assertThat(ScopeAccess.holds(siteOnly, manage, 10L, 20L)).isTrue();
        assertThat(ScopeAccess.holds(siteOnly, manage, 10L, 21L)).isFalse();
        assertThat(ScopeAccess.holds(siteOnly, "alarm.read", 10L, 20L)).isFalse();

        AuthorizedScope projectOnly = scope(true, project(10, manage));
        assertThat(ScopeAccess.holds(projectOnly, manage, 10L, 20L)).isTrue();
        assertThat(ScopeAccess.holds(projectOnly, manage, 11L, null)).isFalse();
        assertThat(ScopeAccess.holds(projectOnly, manage, null, null)).isFalse();

        assertThat(ScopeAccess.holds(null, manage, null, null)).isTrue();
    }

    @Test
    void noContextAllowsEverything() {
        AuthorizationContext.clear();
        assertThat(ScopeAccess.allows(W, null, null)).isTrue();
        assertThat(ScopeAccess.allows(null, W, 10L, 20L)).isTrue();
        assertThat(ScopeAccess.withPermission(W, () -> AuthorizationContext.current())).isNull();
    }

    @Test
    void currentRequestScopeIsUsed() {
        AuthorizationContext.set(scope(true, project(10, P)), P);
        assertThat(ScopeAccess.allows(P, 10L, null)).isTrue();
        assertThat(ScopeAccess.allows(P, null, null)).isFalse();
    }

    @Test
    void withPermissionRestoresAfterException() {
        AuthorizedScope s = scope(true, tenant(P, W));
        AuthorizationContext.set(s, P);
        assertThat(ScopeAccess.withPermission(W, () -> AuthorizationContext.current().permission())).isEqualTo(W);
        assertThat(AuthorizationContext.current().permission()).isEqualTo(P);
        assertThatThrownBy(() -> ScopeAccess.withPermission(W, () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(AuthorizationContext.current().permission()).isEqualTo(P);
        assertThat(AuthorizationContext.current().scope()).isSameAs(s);
    }
}
