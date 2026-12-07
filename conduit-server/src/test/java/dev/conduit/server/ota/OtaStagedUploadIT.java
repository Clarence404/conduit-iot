package dev.conduit.server.ota;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import java.util.Map;

import static dev.conduit.server.ota.OtaPackageApiIT.randomBytes;
import static dev.conduit.server.ota.OtaPackageApiIT.sha256;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 选中即上传（2026-12-07 暂存上传设计）集成测试，shadow 授权模式、包上限 3 MiB：暂存上传分块与校验值、暂存对列表 / 选包 /
 * 删除接口不可见、保存为正式包（只改一行）、保存时的版本重复 / 校验值不符 / 暂存不存在 / 他产品暂存、删除暂存、
 * 超限与空文件、只读身份、跨租户。
 */
@SpringBootTest(properties = "conduit.ota.max-package-bytes=3145728")
class OtaStagedUploadIT extends IntegrationTestBase {

    static final int MIB = 1024 * 1024;

    @Autowired
    OtaPackageService packageService;

    String auth;
    String productKey;

    @BeforeEach
    void setUp() throws Exception {
        auth = bearer(loginAsAdmin());
        productKey = newProduct("暂存测试产品");
    }

    private String newProduct(String name) throws Exception {
        return JsonPath.read(mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.productKey");
    }

    private ResultActions stage(String token, String pk, byte[] data) throws Exception {
        return mvc.perform(multipart("/api/v1/products/{pk}/firmware/staging", pk)
                .file(new MockMultipartFile("file", "D:\\out\\meter.bin", "application/octet-stream", data))
                .header(HttpHeaders.AUTHORIZATION, token));
    }

    private long stageOk(String pk, byte[] data) throws Exception {
        String body = stage(auth, pk, data).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private ResultActions save(String token, String pk, String json) throws Exception {
        return mvc.perform(post("/api/v1/products/{pk}/firmware", pk).header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private Map<String, Object> pkgRow(long id) {
        return jdbc.queryForMap("select state, version, size_bytes, sha256, created_by_name from ota_package where id = ?",
                id);
    }

    private int chunkCount(long id) {
        return jdbc.queryForObject("select count(*) from ota_package_chunk where package_id = ?", Integer.class, id);
    }

    private boolean exists(long id) {
        return jdbc.queryForObject("select count(*) from ota_package where id = ?", Integer.class, id) == 1;
    }

    @Test
    void stagingWritesChunksAndReturnsChecksum() throws Exception {
        byte[] data = randomBytes(2 * MIB + 7, 101);

        String body = stage(auth, productKey, data).andExpect(status().isCreated())
                .andExpect(jsonPath("$.fileName").value("meter.bin"))
                .andExpect(jsonPath("$.size").value(data.length))
                .andExpect(jsonPath("$.sha256").value(sha256(data)))
                .andReturn().getResponse().getContentAsString();
        long id = ((Number) JsonPath.read(body, "$.id")).longValue();

        assertThat(pkgRow(id)).containsEntry("state", "STAGED").containsEntry("version", null)
                .containsEntry("created_by_name", "admin");
        assertThat(chunkCount(id)).isEqualTo(3);
    }

    @Test
    void stagedPackageIsInvisibleToListSelectionAndDelete() throws Exception {
        long id = stageOk(productKey, randomBytes(100, 102));
        long productId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, productKey);

        mvc.perform(get("/api/v1/products/{pk}/firmware", productKey).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        assertThat(TenantContext.callAs(defaultTenantId(), () -> packageService.findForProduct(productId, id)))
                .isEmpty();
        mvc.perform(delete("/api/v1/products/{pk}/firmware/{id}", productKey, id)
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PACKAGE_NOT_FOUND"));
        assertThat(exists(id)).isTrue();
    }

    @Test
    void saveTurnsStagingIntoPackageWithoutCopying() throws Exception {
        byte[] data = randomBytes(MIB + 5, 103);
        long id = stageOk(productKey, data);

        save(auth, productKey, "{\"stagingId\":" + id + ",\"version\":\"2.0.0\",\"sha256\":\""
                + sha256(data).toUpperCase() + "\",\"description\":\"新版计量\",\"sign\":\"MEUC\",\"signAlg\":\"ECDSA-SHA256\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.version").value("2.0.0"))
                .andExpect(jsonPath("$.fileName").value("meter.bin"))
                .andExpect(jsonPath("$.size").value(data.length))
                .andExpect(jsonPath("$.sha256").value(sha256(data)))
                .andExpect(jsonPath("$.signAlg").value("ECDSA-SHA256"))
                .andExpect(jsonPath("$.description").value("新版计量"));

        assertThat(pkgRow(id)).containsEntry("state", "READY");
        assertThat(chunkCount(id)).isEqualTo(2);
        mvc.perform(get("/api/v1/products/{pk}/firmware", productKey).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].version").value("2.0.0"));
        // 已保存的不能再当暂存保存或删除
        save(auth, productKey, "{\"stagingId\":" + id + ",\"version\":\"2.0.1\"}")
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("STAGING_NOT_FOUND"));
        mvc.perform(delete("/api/v1/products/{pk}/firmware/staging/{id}", productKey, id)
                .header(HttpHeaders.AUTHORIZATION, auth)).andExpect(status().isNotFound());
    }

    @Test
    void checksumMismatchKeepsStagingForRetry() throws Exception {
        byte[] data = randomBytes(500, 104);
        long id = stageOk(productKey, data);

        save(auth, productKey, "{\"stagingId\":" + id + ",\"version\":\"1.0.0\",\"sha256\":\"" + "c".repeat(64) + "\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CHECKSUM_MISMATCH"));
        assertThat(pkgRow(id)).containsEntry("state", "STAGED");

        save(auth, productKey, "{\"stagingId\":" + id + ",\"version\":\"1.0.0\",\"sha256\":\"" + sha256(data) + "\"}")
                .andExpect(status().isCreated());
    }

    @Test
    void duplicateVersionOnSaveIs409AndKeepsStaging() throws Exception {
        long first = stageOk(productKey, randomBytes(10, 105));
        save(auth, productKey, "{\"stagingId\":" + first + ",\"version\":\"1.0.0\"}").andExpect(status().isCreated());
        long second = stageOk(productKey, randomBytes(10, 106));

        save(auth, productKey, "{\"stagingId\":" + second + ",\"version\":\"1.0.0\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PACKAGE_VERSION_EXISTS"));
        assertThat(pkgRow(second)).containsEntry("state", "STAGED");
    }

    @Test
    void saveValidatesFieldsAndStaging() throws Exception {
        long id = stageOk(productKey, randomBytes(10, 107));

        save(auth, productKey, "{\"version\":\"1.0.0\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        save(auth, productKey, "{\"stagingId\":" + id + ",\"version\":\".bad\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        save(auth, productKey, "{\"stagingId\":" + id + ",\"version\":\"1.0.0\",\"sign\":\"x\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        save(auth, productKey, "{\"stagingId\":999999999,\"version\":\"1.0.0\"}")
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("STAGING_NOT_FOUND"));

        // 另一个产品的暂存不能保存到本产品
        String other = newProduct("另一个暂存产品");
        long foreign = stageOk(other, randomBytes(10, 108));
        save(auth, productKey, "{\"stagingId\":" + foreign + ",\"version\":\"1.0.0\"}")
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("STAGING_NOT_FOUND"));
        assertThat(pkgRow(foreign)).containsEntry("state", "STAGED");
    }

    @Test
    void discardDeletesStagingAndChunks() throws Exception {
        long id = stageOk(productKey, randomBytes(MIB + 1, 109));
        String other = newProduct("删除暂存的另一个产品");

        mvc.perform(delete("/api/v1/products/{pk}/firmware/staging/{id}", other, id)
                .header(HttpHeaders.AUTHORIZATION, auth)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("STAGING_NOT_FOUND"));
        mvc.perform(delete("/api/v1/products/{pk}/firmware/staging/{id}", productKey, id)
                .header(HttpHeaders.AUTHORIZATION, auth)).andExpect(status().isNoContent());

        assertThat(exists(id)).isFalse();
        assertThat(chunkCount(id)).isZero();
    }

    @Test
    void stagingRejectsOversizeEmptyAndMissingFile() throws Exception {
        stage(auth, productKey, new byte[0]).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("EMPTY_FILE"));
        stage(auth, productKey, randomBytes(3 * MIB + 1, 110)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("FILE_TOO_LARGE"));
        mvc.perform(multipart("/api/v1/products/{pk}/firmware/staging", productKey)
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        assertThat(jdbc.queryForObject("select count(*) from ota_package k join product p on p.id = k.product_id "
                + "where p.product_key = ?", Integer.class, productKey)).isZero();
    }

    @Test
    void viewerCannotStageSaveOrDiscard() throws Exception {
        long id = stageOk(productKey, randomBytes(10, 111));
        String viewer = bearer(login(createUser(defaultTenantId(), "TENANT_VIEWER", false), TEST_PASSWORD));

        stage(viewer, productKey, randomBytes(10, 112)).andExpect(status().isForbidden());
        save(viewer, productKey, "{\"stagingId\":" + id + ",\"version\":\"1.0.0\"}").andExpect(status().isForbidden());
        mvc.perform(delete("/api/v1/products/{pk}/firmware/staging/{id}", productKey, id)
                .header(HttpHeaders.AUTHORIZATION, viewer)).andExpect(status().isForbidden());
        assertThat(pkgRow(id)).containsEntry("state", "STAGED");
    }

    @Test
    void foreignTenantProductIs404() throws Exception {
        String foreignPk = createDevice(createTenant("ota-stg-"), "ENABLED").productKey();

        stage(auth, foreignPk, randomBytes(10, 113)).andExpect(status().isNotFound());
        save(auth, foreignPk, "{\"stagingId\":1,\"version\":\"1.0.0\"}").andExpect(status().isNotFound());
    }
}
