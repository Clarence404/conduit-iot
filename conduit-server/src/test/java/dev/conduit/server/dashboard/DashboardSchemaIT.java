package dev.conduit.server.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V26 仪表盘表结构（V0.6-A spec 5.1）：布局大小 check、范围二选一、组合外键拒绝跨租户、租户内名称唯一，实体经 Mapper 往返。 */
class DashboardSchemaIT extends IntegrationTestBase {

    @Autowired
    DashboardMapper mapper;

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private long projectId(long tenantId) {
        return jdbc.queryForObject("select id from project where tenant_id = ? and is_default", Long.class, tenantId);
    }

    private long siteId(long tenantId) {
        return jdbc.queryForObject("select id from site where tenant_id = ? and is_default", Long.class, tenantId);
    }

    private long insert(long tenantId, String name, Long projectId, Long siteId, String layout) {
        return jdbc.queryForObject("""
                insert into dashboard (tenant_id, scope_project_id, scope_site_id, name, layout, created_by_name, updated_by_name)
                values (?, ?, ?, ?, ?::jsonb, 'tester', 'tester') returning id
                """, Long.class, tenantId, projectId, siteId, name, layout);
    }

    @Test
    void layoutCheckRejectsOver256KiB() {
        long tenant = createTenant("db");
        // jsonb 文本 {"t": "xxx…"} 的开销为 9 字节
        String fits = "{\"t\":\"" + "x".repeat(LayoutValidator.MAX_BYTES - 9) + "\"}";
        insert(tenant, "恰好上限", null, null, fits);
        String over = "{\"t\":\"" + "x".repeat(LayoutValidator.MAX_BYTES - 8) + "\"}";
        assertThatThrownBy(() -> insert(tenant, "超出上限", null, null, over))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_dashboard_layout_size");
    }

    @Test
    void scopeCheckRejectsBoth() {
        long tenant = createTenant("db");
        insert(tenant, "项目范围", projectId(tenant), null, "{}");
        insert(tenant, "站点范围", null, siteId(tenant), "{}");
        assertThatThrownBy(() -> insert(tenant, "两者都填", projectId(tenant), siteId(tenant), "{}"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_dashboard_scope");
    }

    @Test
    void crossTenantScopeRejectedByFk() {
        long t1 = createTenant("db");
        long t2 = createTenant("db");
        assertThatThrownBy(() -> insert(t1, "跨租户项目", projectId(t2), null, "{}"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_dashboard_project");
        assertThatThrownBy(() -> insert(t1, "跨租户站点", null, siteId(t2), "{}"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_dashboard_site");
        // 被引用的站点不能删除（外键不级联，服务层先查引用返回 409，外键兜底）
        insert(t1, "引用默认站点", null, siteId(t1), "{}");
        assertThatThrownBy(() -> jdbc.update("delete from site where id = ?", siteId(t1)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_dashboard_site");
    }

    @Test
    void nameUniquePerTenant() {
        long t1 = createTenant("db");
        long t2 = createTenant("db");
        insert(t1, "运行总览", null, null, "{}");
        insert(t2, "运行总览", null, null, "{}");
        assertThatThrownBy(() -> insert(t1, "运行总览", null, null, "{}"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uk_dashboard_tenant_name");
    }

    /** 实体经 Mapper 往返：layout 以 JsonNode 读写；计数按租户过滤。 */
    @Test
    void entityRoundTripAndTenantFilteredCounts() {
        long t1 = createTenant("db");
        long t2 = createTenant("db");
        insert(t2, "别的租户", projectId(t2), null, "{}");

        JsonNode layout = LayoutValidator.emptyLayout();
        Dashboard d = new Dashboard();
        d.setTenantId(t1);
        d.setScopeSiteId(siteId(t1));
        d.setName("站点看板");
        d.setDescription("说明");
        d.setLayout(layout);
        d.setVersion(1);
        d.setCreatedByName("tester");
        d.setUpdatedByName("tester");
        TenantContext.set(t1);
        mapper.insert(d);
        Dashboard back = mapper.selectById(d.getId());
        assertThat(back.getLayout()).isEqualTo(layout);
        assertThat(back.getScopeProjectId()).isNull();
        assertThat(back.getCreatedAt()).isNotNull();
        assertThat(mapper.countAll()).isEqualTo(1);
        assertThat(mapper.countBySite(siteId(t1))).isEqualTo(1);
        assertThat(mapper.countByProject(projectId(t1))).isZero();
        assertThat(mapper.countByProject(projectId(t2))).isZero();
        TenantContext.set(t2);
        assertThat(mapper.countAll()).isEqualTo(1);
        assertThat(mapper.countByProject(projectId(t2))).isEqualTo(1);
        assertThat(mapper.selectById(d.getId())).isNull();
    }
}
