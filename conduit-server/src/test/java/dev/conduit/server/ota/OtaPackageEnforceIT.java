package dev.conduit.server.ota;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的固件包接口：没有 product.manage 的身份上传与删除按产品子资源规则返回 404（与产品服务定义接口一致），
 * 有 product.read 即可查看列表；他租户产品 404。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class OtaPackageEnforceIT extends IntegrationTestBase {

    String auth;
    String productKey;

    @BeforeEach
    void setUp() throws Exception {
        auth = bearer(loginAsAdmin());
        productKey = JsonPath.read(mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"固件授权产品\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.productKey");
    }

    private long upload(String token, String pk, String version, int expectStatus) throws Exception {
        String body = mvc.perform(multipart("/api/v1/products/{pk}/firmware", pk)
                        .file(new MockMultipartFile("file", "fw.bin", "application/octet-stream", new byte[]{1, 2, 3}))
                        .param("version", version).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().is(expectStatus)).andReturn().getResponse().getContentAsString();
        return expectStatus == 201 ? ((Number) JsonPath.read(body, "$.id")).longValue() : -1;
    }

    @Test
    void viewerWithoutProductManageGets404OnWritesButCanList() throws Exception {
        long id = upload(auth, productKey, "1.0.0", 201);
        String viewer = bearer(login(createUser(defaultTenantId(), "TENANT_VIEWER", false), TEST_PASSWORD));

        upload(viewer, productKey, "2.0.0", 404);
        mvc.perform(delete("/api/v1/products/{pk}/firmware/{id}", productKey, id)
                .header(HttpHeaders.AUTHORIZATION, viewer)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/products/{pk}/firmware", productKey).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        assertThat(jdbc.queryForObject("select count(*) from ota_package where id = ?", Integer.class, id)).isOne();
    }

    @Test
    void adminCanUploadAndDelete() throws Exception {
        long id = upload(auth, productKey, "1.0.0", 201);
        mvc.perform(delete("/api/v1/products/{pk}/firmware/{id}", productKey, id)
                .header(HttpHeaders.AUTHORIZATION, auth)).andExpect(status().isNoContent());
    }

    @Test
    void foreignTenantProductIs404() throws Exception {
        String foreignPk = createDevice(createTenant("ota-"), "ENABLED").productKey();
        upload(auth, foreignPk, "1.0.0", 404);
        mvc.perform(get("/api/v1/products/{pk}/firmware", foreignPk).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound());
    }
}
