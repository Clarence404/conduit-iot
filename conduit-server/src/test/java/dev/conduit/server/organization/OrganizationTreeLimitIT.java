package dev.conduit.server.organization;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 组织树可见节点上限（V0.6-A spec 3.1）：把 {@code conduit.organization.tree-max-nodes} 调小到 5，
 * 恰好 5 个节点放行，6 个节点 400 {@code TREE_TOO_LARGE}。单独成类，因为上限对整个 Spring 上下文生效。
 */
@TestPropertySource(properties = "conduit.organization.tree-max-nodes=5")
class OrganizationTreeLimitIT extends IntegrationTestBase {

    private long tenant;

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from asset where tenant_id = ?", tenant);
    }

    @Test
    void treeTooLargeRejected() throws Exception {
        tenant = createTenant("otl-");
        String admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        long site = jdbc.queryForObject("select id from site where tenant_id = ? and is_default", Long.class, tenant);
        // 默认项目 + 默认站点 + 3 个资产 = 5 个节点：恰好等于上限放行
        Long parent = null;
        for (int level = 1; level <= 3; level++) {
            parent = jdbc.queryForObject("insert into asset (tenant_id, site_id, parent_id, code, name) "
                    + "values (?, ?, ?, ?, ?) returning id", Long.class, tenant, site, parent, unique("a"), "第" + level + "层资产");
        }
        mvc.perform(get("/api/v1/organization/tree").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.nodeCount").value(5));
        // 第 6 个节点
        jdbc.update("insert into asset (tenant_id, site_id, parent_id, code, name) values (?, ?, ?, ?, '第4层资产')",
                tenant, site, parent, unique("a"));
        mvc.perform(get("/api/v1/organization/tree").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("TREE_TOO_LARGE"));
    }
}
