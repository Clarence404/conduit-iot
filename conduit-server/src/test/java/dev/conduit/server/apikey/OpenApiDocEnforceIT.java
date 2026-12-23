package dev.conduit.server.apikey;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的 OpenAPI 文档（V0.7-A）：文档地址不映射权限码，只绑站点的运维人员也能下载；YAML 变体不在权限网关的
 * 登记表里，失败关闭为 403 {@code FORBIDDEN}（终审核对）。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class OpenApiDocEnforceIT extends IntegrationTestBase {

    @Test
    void enforceModeDoc() throws Exception {
        long tenant = createTenant("oax-");
        String admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        // 首次访问使旧租户管理员被接管为兼容 OWNER（与其他 enforce 测试相同）
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        String operator = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", operator).header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"roleKey\":\"OPERATOR\",\"scopeType\":\"SITE\",\"projectCode\":\"default\","
                                + "\"siteCode\":\"default\"}]"))
                .andExpect(status().isOk());

        mvc.perform(get(OpenApiCatalog.DOC_PATH)
                        .header(HttpHeaders.AUTHORIZATION, bearer(login(operator, TEST_PASSWORD))))
                .andExpect(status().isOk());
        mvc.perform(get(OpenApiCatalog.DOC_PATH + ".yaml").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }
}
