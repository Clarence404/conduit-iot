package dev.conduit.server.thingmodel;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 产品服务定义接口集成测试（enforce 授权模式）：增删改查、权限、重复标识、跨租户、级联删除与 V11 约束。 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class ServiceDefinitionApiIT extends IntegrationTestBase {

    static final String REBOOT = """
            {"identifier":"reboot","name":"重启","description":"重启设备","timeoutSeconds":30,
             "inputParams":[{"identifier":"delay","name":"延迟","dataType":"INT","required":true,"min":0,"max":60,"unit":"s"},
                            {"identifier":"mode","name":"模式","dataType":"ENUM",
                             "enumItems":[{"value":0,"label":"软重启"},{"value":1,"label":"硬重启"}]}]}""";

    String auth;

    @BeforeEach
    void login() throws Exception {
        auth = bearer(loginAsAdmin());
    }

    private String createProduct() throws Exception {
        String body = mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"svc\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.productKey");
    }

    private ResultActions postService(String token, String pk, String json) throws Exception {
        return mvc.perform(post("/api/v1/products/{pk}/services", pk).header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    @Test
    void createListUpdateDelete() throws Exception {
        String pk = createProduct();
        postService(auth, pk, REBOOT).andExpect(status().isCreated())
                .andExpect(jsonPath("$.identifier").value("reboot"))
                .andExpect(jsonPath("$.timeoutSeconds").value(30))
                .andExpect(jsonPath("$.inputParams.length()").value(2))
                .andExpect(jsonPath("$.inputParams[0].dataType").value("INT"))
                .andExpect(jsonPath("$.inputParams[1].enumItems[1].label").value("硬重启"));
        postService(auth, pk, "{\"identifier\":\"ping\",\"name\":\"探测\"}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.timeoutSeconds").value(10))
                .andExpect(jsonPath("$.inputParams.length()").value(0));

        mvc.perform(get("/api/v1/products/{pk}/services", pk).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].identifier").value("reboot"));

        mvc.perform(put("/api/v1/products/{pk}/services/{id}", pk, "ping").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"探测2\",\"timeoutSeconds\":5}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("探测2"))
                .andExpect(jsonPath("$.timeoutSeconds").value(5))
                .andExpect(jsonPath("$.description").doesNotExist());

        mvc.perform(delete("/api/v1/products/{pk}/services/{id}", pk, "ping").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());
        mvc.perform(delete("/api/v1/products/{pk}/services/{id}", pk, "ping").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/products/{pk}/services", pk).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void invalidDefinitionIs400() throws Exception {
        String pk = createProduct();
        postService(auth, pk, "{\"identifier\":\"1bad\",\"name\":\"x\"}").andExpect(status().isBadRequest());
        postService(auth, pk, "{\"identifier\":\"a\",\"name\":\"x\",\"timeoutSeconds\":4}")
                .andExpect(status().isBadRequest());
    }

    @Test
    void duplicateIdentifierIs409() throws Exception {
        String pk = createProduct();
        postService(auth, pk, REBOOT).andExpect(status().isCreated());
        postService(auth, pk, REBOOT).andExpect(status().isConflict());
    }

    @Test
    void viewerCanReadButNotWrite() throws Exception {
        String pk = createProduct();
        postService(auth, pk, REBOOT).andExpect(status().isCreated());
        String viewer = bearer(login(createUser(defaultTenantId(), "TENANT_VIEWER", false), TEST_PASSWORD));

        mvc.perform(get("/api/v1/products/{pk}/services", pk).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));
        // enforce 下产品子资源被拒统一按「资源不存在」处理（PermissionGateFilter 的直接资源规则）
        postService(viewer, pk, "{\"identifier\":\"x\",\"name\":\"x\"}").andExpect(status().isNotFound());
        mvc.perform(put("/api/v1/products/{pk}/services/reboot", pk).header(HttpHeaders.AUTHORIZATION, viewer)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"x\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/products/{pk}/services/reboot", pk).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select count(*) from product_service where identifier = 'reboot'",
                Integer.class)).isGreaterThanOrEqualTo(1);
    }

    @Test
    void foreignTenantProductIs404() throws Exception {
        long other = createTenant("svc");
        String foreignPk = createDevice(other, "ENABLED").productKey();
        mvc.perform(get("/api/v1/products/{pk}/services", foreignPk).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound());
        postService(auth, foreignPk, REBOOT).andExpect(status().isNotFound());
    }

    @Test
    void deletingProductCascadesServices() throws Exception {
        String pk = createProduct();
        postService(auth, pk, REBOOT).andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("select count(*) from product_service s join product p on p.id = s.product_id "
                + "where p.product_key = ?", Integer.class, pk)).isEqualTo(1);
        jdbc.update("delete from product where product_key = ?", pk);
        assertThat(jdbc.queryForObject("select count(*) from product_service where identifier = 'reboot' "
                + "and product_id not in (select id from product)", Integer.class)).isZero();
    }

    @Test
    void v11AddsDeviceTenantIdUniqueConstraintAndCommandTable() {
        assertThat(jdbc.queryForObject(
                "select count(*) from pg_constraint where conname = 'uk_device_tenant_id'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from information_schema.tables where table_name = 'device_command'",
                Integer.class)).isEqualTo(1);
    }
}
