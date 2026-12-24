package dev.conduit.server.ota;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 固件包接口集成测试（shadow 授权模式，包上限配小为 3 MiB）：上传分块与校验值、版本重复、空文件、上限边界、
 * 流式分块写入、签名字段、列表倒序、删除占用与已结束引用、只读身份、跨租户。
 */
@SpringBootTest(properties = "conduit.ota.max-package-bytes=3145728")
class OtaPackageApiIT extends IntegrationTestBase {

    static final int MIB = 1024 * 1024;

    @MockitoSpyBean
    OtaPackageStore store;

    String auth;
    String productKey;

    @BeforeEach
    void setUp() throws Exception {
        auth = bearer(loginAsAdmin());
        productKey = JsonPath.read(mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"固件测试产品\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.productKey");
        clearInvocations(store);
    }

    static byte[] randomBytes(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private ResultActions upload(String token, String pk, String version, byte[] data, Map<String, String> extra)
            throws Exception {
        MockMultipartHttpServletRequestBuilder req = multipart("/api/v1/products/{pk}/firmware", pk)
                .file(new MockMultipartFile("file", "C:\\build\\fw.bin", "application/octet-stream", data));
        if (version != null) {
            req.param("version", version);
        }
        extra.forEach(req::param);
        return mvc.perform(req.header(HttpHeaders.AUTHORIZATION, token));
    }

    private ResultActions upload(String version, byte[] data) throws Exception {
        return upload(auth, productKey, version, data, Map.of());
    }

    private int packageCount(String pk) {
        return jdbc.queryForObject("select count(*) from ota_package k join product p on p.id = k.product_id "
                + "where p.product_key = ?", Integer.class, pk);
    }

    private TestDevice deviceOfProduct() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        jdbc.update("update device set product_id = (select id from product where product_key = ?) "
                + "where device_key = ?", productKey, d.deviceKey());
        return d;
    }

    private void insertUpgrade(String id, TestDevice device, long packageId, String state) {
        jdbc.update("""
                insert into device_ota_upgrade (id, tenant_id, device_id, package_id, target_version, state, token_hash,
                                                created_by_name, notified_at, expires_at)
                select ?, tenant_id, id, ?, '1.0.0', ?, repeat('0', 64), '测试员', now(), now() + interval '1 hour'
                  from device where device_key = ?
                """, id, packageId, state, device.deviceKey());
    }

    @Test
    void uploadSplitsIntoChunksAndHashes() throws Exception {
        byte[] data = randomBytes(2 * MIB + MIB / 2, 1);

        String body = upload(auth, productKey, "1.2.0", data, Map.of("description", "修复缺陷"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value("1.2.0"))
                .andExpect(jsonPath("$.fileName").value("fw.bin"))
                .andExpect(jsonPath("$.size").value(data.length))
                .andExpect(jsonPath("$.sha256").value(sha256(data)))
                .andExpect(jsonPath("$.description").value("修复缺陷"))
                .andExpect(jsonPath("$.createdByName").value("admin"))
                .andExpect(jsonPath("$.createdAt").exists())
                .andReturn().getResponse().getContentAsString();
        long id = ((Number) JsonPath.read(body, "$.id")).longValue();

        List<Map<String, Object>> chunks = jdbc.queryForList(
                "select seq, data, tenant_id from ota_package_chunk where package_id = ? order by seq", id);
        assertThat(chunks).hasSize(3);
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        for (int i = 0; i < chunks.size(); i++) {
            assertThat(chunks.get(i).get("seq")).isEqualTo(i);
            assertThat(((Number) chunks.get(i).get("tenant_id")).longValue()).isEqualTo(defaultTenantId());
            joined.write((byte[]) chunks.get(i).get("data"));
        }
        assertThat(((byte[]) chunks.get(0).get("data")).length).isEqualTo(MIB);
        assertThat(((byte[]) chunks.get(2).get("data")).length).isEqualTo(MIB / 2);
        assertThat(joined.toByteArray()).isEqualTo(data);
        assertThat(jdbc.queryForObject("select size_bytes from ota_package where id = ?", Long.class, id))
                .isEqualTo(data.length);
    }

    @Test
    void matchingChecksumAcceptedInAnyCase() throws Exception {
        byte[] data = randomBytes(1000, 2);
        upload(auth, productKey, "1.0.0", data, Map.of("sha256", sha256(data).toUpperCase()))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.sha256").value(sha256(data)));
    }

    @Test
    void checksumMismatchIs400() throws Exception {
        upload(auth, productKey, "1.0.0", randomBytes(MIB + 10, 3), Map.of("sha256", "0".repeat(64)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CHECKSUM_MISMATCH"));
        assertThat(packageCount(productKey)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from ota_package_chunk where package_id not in "
                + "(select id from ota_package)", Integer.class)).isZero();
        // 格式不对的校验值是字段错误
        upload(auth, productKey, "1.0.0", randomBytes(10, 3), Map.of("sha256", "xyz"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void duplicateVersionIs409() throws Exception {
        upload("1.0.0", randomBytes(100, 4)).andExpect(status().isCreated());

        upload("1.0.0", randomBytes(200, 5)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PACKAGE_VERSION_EXISTS"));
        assertThat(packageCount(productKey)).isOne();
    }

    @Test
    void emptyFileIs400() throws Exception {
        upload("1.0.0", new byte[0]).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("EMPTY_FILE"));
        assertThat(packageCount(productKey)).isZero();
    }

    @Test
    void exactlyMaxSizeUploads() throws Exception {
        byte[] data = randomBytes(3 * MIB, 6);
        upload("3.0.0", data).andExpect(status().isCreated()).andExpect(jsonPath("$.size").value(3 * MIB))
                .andExpect(jsonPath("$.sha256").value(sha256(data)));
        assertThat(jdbc.queryForObject("select count(*) from ota_package_chunk c join ota_package k "
                + "on k.id = c.package_id where k.version = '3.0.0' and k.product_id = "
                + "(select id from product where product_key = ?)", Integer.class, productKey)).isEqualTo(3);
    }

    @Test
    void overMaxIs400() throws Exception {
        upload("3.0.1", randomBytes(3 * MIB + 1, 7)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("FILE_TOO_LARGE"));
        assertThat(packageCount(productKey)).isZero();
    }

    @Test
    void uploadStreamsInChunks() throws Exception {
        upload("2.0.0", randomBytes(2 * MIB + 5, 8)).andExpect(status().isCreated());

        ArgumentCaptor<byte[]> captor = ArgumentCaptor.forClass(byte[].class);
        verify(store, atLeastOnce()).insertChunk(anyLong(), anyLong(), anyInt(), captor.capture());
        List<byte[]> written = captor.getAllValues();
        assertThat(written).hasSize(3);
        assertThat(written).allSatisfy(chunk -> assertThat(chunk.length).isLessThanOrEqualTo(MIB));
        assertThat(written.get(2)).hasSize(5);
    }

    @Test
    void fieldValidation() throws Exception {
        byte[] data = randomBytes(10, 9);
        upload(auth, productKey, "1.0.0", data, Map.of("sign", "c2lnbg=="))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        upload(auth, productKey, "-1", data, Map.of())
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        upload(auth, productKey, null, data, Map.of())
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        upload(auth, productKey, "1.0.0", data, Map.of("description", "x".repeat(257)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        upload(auth, productKey, "1.0.0", data, Map.of("sign", "s".repeat(1025), "signAlg", "ed25519"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        upload(auth, productKey, "1.0.0", data, Map.of("sign", "s", "signAlg", "a".repeat(33)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(multipart("/api/v1/products/{pk}/firmware", productKey).param("version", "1.0.0")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        assertThat(packageCount(productKey)).isZero();
    }

    @Test
    void signWithoutAlgIs400() throws Exception {
        upload(auth, productKey, "1.0.0", randomBytes(10, 10), Map.of("sign", "c2lnbg=="))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        upload(auth, productKey, "1.0.0", randomBytes(10, 10), Map.of("sign", "c2lnbg==", "signAlg", "ed25519"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.sign").value("c2lnbg=="))
                .andExpect(jsonPath("$.signAlg").value("ed25519"));
    }

    @Test
    void listNewestFirst() throws Exception {
        upload("1.0.0", randomBytes(10, 11)).andExpect(status().isCreated());
        upload("1.1.0", randomBytes(10, 12)).andExpect(status().isCreated());
        upload("1.2.0", randomBytes(10, 13)).andExpect(status().isCreated());

        mvc.perform(get("/api/v1/products/{pk}/firmware", productKey).param("size", "2")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].version").value("1.2.0"))
                .andExpect(jsonPath("$.items[1].version").value("1.1.0"));
        mvc.perform(get("/api/v1/products/{pk}/firmware", productKey).param("page", "2").param("size", "2")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].version").value("1.0.0"));
    }

    @Test
    void deleteInUseIs409() throws Exception {
        long id = ((Number) JsonPath.read(upload("1.0.0", randomBytes(10, 14)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id")).longValue();
        insertUpgrade(unique("u-"), deviceOfProduct(), id, "NOTIFIED");

        mvc.perform(delete("/api/v1/products/{pk}/firmware/{id}", productKey, id)
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PACKAGE_IN_USE"));
        assertThat(packageCount(productKey)).isOne();
    }

    /** 包被进行中的升级引用：409 PACKAGE_IN_USE，中文与迁移前一致，英文按 Accept-Language 生成。 */
    @Test
    void packageInUseEnglish() throws Exception {
        long id = ((Number) JsonPath.read(upload("1.0.0", randomBytes(10, 16)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id")).longValue();
        insertUpgrade(unique("u-"), deviceOfProduct(), id, "IN_PROGRESS");

        mvc.perform(delete("/api/v1/products/{pk}/firmware/{id}", productKey, id)
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PACKAGE_IN_USE"))
                .andExpect(jsonPath("$.detail").value("该固件包正被进行中的升级使用，升级结束后才能删除"));
        mvc.perform(delete("/api/v1/products/{pk}/firmware/{id}", productKey, id)
                        .header(HttpHeaders.AUTHORIZATION, auth).header(HttpHeaders.ACCEPT_LANGUAGE, "en"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PACKAGE_IN_USE"))
                .andExpect(jsonPath("$.detail").value(
                        "This firmware package is used by an ongoing OTA upgrade; delete it after the upgrade ends"));
        assertThat(packageCount(productKey)).isOne();
    }

    @Test
    void deleteAfterFinishedUpgradeKeepsRecord() throws Exception {
        long id = ((Number) JsonPath.read(upload("1.0.0", randomBytes(MIB + 1, 15)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id")).longValue();
        String upgradeId = unique("u-");
        insertUpgrade(upgradeId, deviceOfProduct(), id, "SUCCEEDED");

        mvc.perform(delete("/api/v1/products/{pk}/firmware/{id}", productKey, id)
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());

        assertThat(packageCount(productKey)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from ota_package_chunk where package_id = ?",
                Integer.class, id)).isZero();
        Map<String, Object> row = jdbc.queryForMap(
                "select package_id, target_version from device_ota_upgrade where id = ?", upgradeId);
        assertThat(row.get("package_id")).isNull();
        assertThat(row.get("target_version")).isEqualTo("1.0.0");
    }

    @Test
    void deleteUnknownOrOtherProductsPackageIs404() throws Exception {
        long id = ((Number) JsonPath.read(upload("1.0.0", randomBytes(10, 16)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id")).longValue();
        String otherPk = JsonPath.read(mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"另一个产品\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.productKey");

        mvc.perform(delete("/api/v1/products/{pk}/firmware/{id}", otherPk, id).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PACKAGE_NOT_FOUND"));
        mvc.perform(delete("/api/v1/products/{pk}/firmware/{id}", productKey, 999999999L)
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PACKAGE_NOT_FOUND"));
        assertThat(packageCount(productKey)).isOne();
    }

    @Test
    void viewerCannotUploadOrDeleteButCanList() throws Exception {
        long id = ((Number) JsonPath.read(upload("1.0.0", randomBytes(10, 17)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id")).longValue();
        String viewer = bearer(login(createUser(defaultTenantId(), "TENANT_VIEWER", false), TEST_PASSWORD));

        upload(viewer, productKey, "2.0.0", randomBytes(10, 18), Map.of()).andExpect(status().isForbidden());
        mvc.perform(delete("/api/v1/products/{pk}/firmware/{id}", productKey, id)
                .header(HttpHeaders.AUTHORIZATION, viewer)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/products/{pk}/firmware", productKey).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        assertThat(packageCount(productKey)).isOne();
    }

    @Test
    void foreignTenantProductIs404() throws Exception {
        String foreignPk = createDevice(createTenant("ota-"), "ENABLED").productKey();

        mvc.perform(get("/api/v1/products/{pk}/firmware", foreignPk).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound());
        upload(auth, foreignPk, "1.0.0", randomBytes(10, 19), Map.of()).andExpect(status().isNotFound());
        assertThat(packageCount(foreignPk)).isZero();
    }
}
