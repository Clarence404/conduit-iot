package dev.conduit.server.apikey;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 租户限流上限低于 1000 时（conduit.api.tenant-rate-limit=50），单把密钥的 rateLimit 上限随之为 50（V0.7-A spec 9.1）；
 * 列表的 maxRateLimit 告诉界面上限。缺省值（此处配成 60）高于上限时取上限。
 */
@SpringBootTest(properties = {"conduit.api.tenant-rate-limit=50", "conduit.api.default-rate-limit=60"})
class MyApiKeyTenantLimitIT extends IntegrationTestBase {

    @Test
    void rateAboveTenantLimit() throws Exception {
        long tenant = createTenant("akl-");
        String user = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, user)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"a\",\"access\":\"FULL\",\"rateLimit\":51}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("rateLimit"));
        mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, user)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"b\",\"access\":\"FULL\",\"rateLimit\":50}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, user)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"c\",\"access\":\"FULL\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.key.rateLimit").value(50));
        mvc.perform(get("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.maxRateLimit").value(50));
    }
}
