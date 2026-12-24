package dev.conduit.server.dashboard;

import dev.conduit.server.web.TestErrorMessages;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.dashboard.DashboardDtos.ScopeRequest;
import dev.conduit.server.dashboard.DashboardDtos.UpdateDashboardRequest;
import dev.conduit.server.web.ApiException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 仪表盘服务的纯逻辑与并发边界（V0.6-A spec 5.4）：复制的默认名称、LIKE 关键字转义、范围字段校验，
 * 以及版本冲突时复核管理权限。
 */
class DashboardServiceTest {

    @Test
    void copyNameAddsSuffixAndTruncates() {
        assertThat(DashboardService.copyName("光伏总览", Set.of(), " 副本")).isEqualTo("光伏总览 副本");
        assertThat(DashboardService.copyName("光伏总览", Set.of("光伏总览 副本"), " 副本")).isEqualTo("光伏总览 副本 2");

        // 63 字原名：「 副本」3 字，原名截到 61 字；已有「X 副本」「X 副本 2」时得「 副本 3」，原名截到 59 字
        String base = "长".repeat(63);
        String x = "长".repeat(61);
        assertThat(DashboardService.copyName(base, Set.of(), " 副本")).isEqualTo(x + " 副本").hasSize(64);
        String third = DashboardService.copyName(base, Set.of(x + " 副本", "长".repeat(59) + " 副本 2"), " 副本");
        assertThat(third).isEqualTo("长".repeat(59) + " 副本 3");
        assertThat(third.codePointCount(0, third.length())).isEqualTo(64);

        // 按 Unicode 字符计（代理对不被截半）
        String emoji = "😀".repeat(63);
        String copied = DashboardService.copyName(emoji, Set.of(), " 副本");
        assertThat(copied.codePointCount(0, copied.length())).isEqualTo(64);
        assertThat(copied).startsWith("😀".repeat(61)).endsWith(" 副本");
    }

    @Test
    void likeLiteralEscapesWildcards() {
        assertThat(DashboardService.likeLiteral("100%_达标\\")).isEqualTo("100\\%\\_达标\\\\");
        assertThat(DashboardService.likeLiteral("光伏")).isEqualTo("光伏");
    }

    @Test
    void updateScopeIsRequiredAndTenantExplicit() {
        assertThatThrownBy(() -> DashboardService.fields("看板", null, null, true))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo("INVALID_REQUEST");
                    assertThat(e.properties()).containsEntry("path", "scope");
                });
        assertThatThrownBy(() -> DashboardService.fields("看板", null, new ScopeRequest(null, null, null), true))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.properties()).containsEntry("path", "scope"));
        assertThatThrownBy(() -> DashboardService.fields("看板", null, new ScopeRequest("SITE", "p1", null), false))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.properties()).containsEntry("path", "scope"));
        assertThatThrownBy(() -> DashboardService.fields("看板", null, new ScopeRequest("ASSET", null, null), false))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.properties()).containsEntry("path", "scope.type"));
        assertThat(DashboardService.fields("看板", null, new ScopeRequest("TENANT", null, null), true).scope().type())
                .isEqualTo("TENANT");
        assertThat(DashboardService.fields("看板", null, new ScopeRequest(null, "p1", null), true).scope().type())
                .isEqualTo("PROJECT");
        // 创建时不给范围 = 全租户；说明省略即为 null（修改时即清除）
        DashboardService.Fields created = DashboardService.fields("看板", "  ", null, false);
        assertThat(created.scope().type()).isEqualTo("TENANT");
        assertThat(created.description()).isNull();
    }

    /** 条件更新 0 行后重读：调用者已不能管理该仪表盘（被并发移出范围）时 404，不返回带更新人的 409。 */
    @Test
    void versionConflictRechecksAccess() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Dashboard.class);
        DashboardMapper mapper = mock(DashboardMapper.class);
        DashboardAccess access = mock(DashboardAccess.class);
        Dashboard old = row(1, null);
        Dashboard moved = row(2, 99L);
        moved.setUpdatedByName("other-admin");
        when(mapper.selectById(7L)).thenReturn(old, moved);
        when(mapper.update(any(), any())).thenReturn(0);
        when(access.allows(old, DashboardAccess.MANAGE)).thenReturn(true);
        when(access.allows(eq(moved), any())).thenReturn(false);
        DashboardService service = new DashboardService(mapper, access, null, null, null, null,
                TestErrorMessages.texts());
        AuthPrincipal actor = new AuthPrincipal(1, 1L, "u", Roles.TENANT_ADMIN);
        UpdateDashboardRequest r = new UpdateDashboardRequest("看板", null, new ScopeRequest("TENANT", null, null),
                new ObjectMapper().createObjectNode().set("widgets", new ObjectMapper().createArrayNode()), 1);

        assertThatThrownBy(() -> service.update(actor, 7L, r))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(e.properties()).doesNotContainKey("updatedByName");
                });

        // 仍可管理时是带当前版本与更新人的 409
        when(mapper.selectById(7L)).thenReturn(old, moved);
        when(access.allows(eq(moved), any())).thenReturn(true);
        assertThatThrownBy(() -> service.update(actor, 7L, r))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo("DASHBOARD_VERSION_CONFLICT");
                    assertThat(e.properties()).containsEntry("version", 2).containsEntry("updatedByName", "other-admin");
                });
    }

    private static Dashboard row(int version, Long projectId) {
        Dashboard d = new Dashboard();
        d.setId(7L);
        d.setTenantId(1L);
        d.setName("看板");
        d.setScopeProjectId(projectId);
        d.setVersion(version);
        d.setUpdatedByName("u");
        return d;
    }
}
