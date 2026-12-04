package dev.conduit.server.ota;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.command.DownlinkCodec;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.domain.Range;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 固件令牌下载（V0.4-C spec 4.2、4.3）：真实 HTTP、不带 JWT，只凭通知里的一次性令牌。全文件 200 与 SHA-256 一致、
 * 跨块与开区间续传 206 逐字节一致、越界 416、令牌缺失 / 错误 / 升级取消 / 过期 / 设备停用一律 404、
 * 租户停用 404、他租户升级 id 只配它自己的令牌且只给它自己的包、ETag 为 SHA-256、中途块缺失或读库失败时中断连接
 * 而不是假装成功或在固件内容后追加错误 JSON。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OtaDownloadIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MIB = 1024 * 1024;

    @LocalServerPort
    int port;

    @Autowired
    PresenceStore presence;

    @Autowired
    DownlinkBusProperties downProps;

    @MockitoSpyBean
    OtaPackageStore store;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    String admin;
    TestDevice device;
    byte[] firmware;
    long packageId;

    /** 一次已下发的升级：id 与通知里的令牌。 */
    record Issued(String id, String token) {
    }

    @BeforeEach
    void setUp() throws Exception {
        admin = bearer(loginAsAdmin());
        device = createDevice(defaultTenantId(), "ENABLED");
        presence.apply(device.deviceKey(), true, System.currentTimeMillis(), "10.0.0.1");
        firmware = randomBytes(2 * MIB + MIB / 2 + 3, 7);
        packageId = upload(admin, device.productKey(), "2.0.0", firmware);
    }

    static byte[] randomBytes(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private long upload(String token, String productKey, String version, byte[] data) throws Exception {
        String body = mvc.perform(multipart("/api/v1/products/{pk}/firmware", productKey)
                        .file(new MockMultipartFile("file", "fw.bin", "application/octet-stream", data))
                        .param("version", version).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    /** 经接口发起升级，从下行流取出通知里的令牌。 */
    private Issued issue(String token, TestDevice d, long pkgId) throws Exception {
        String body = mvc.perform(post("/api/v1/devices/{dk}/ota-upgrades", d.deviceKey())
                        .header(HttpHeaders.AUTHORIZATION, token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":" + pkgId + "}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(body, "$.id");
        String payload = redis.opsForStream().range(downProps.streamKey(), Range.unbounded()).stream()
                .map(r -> {
                    Map<String, String> fields = new LinkedHashMap<>();
                    r.getValue().forEach((k, v) -> fields.put(String.valueOf(k), String.valueOf(v)));
                    return DownlinkCodec.fromFields(fields);
                })
                .filter(c -> c.commandId().equals(id)).findFirst().orElseThrow().payload();
        JsonNode node = JSON.readTree(payload);
        return new Issued(id, node.get("token").asText());
    }

    private HttpResponse<byte[]> download(String id, String token, String range) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://localhost:" + port
                + "/api/v1/ota/download/" + id)).timeout(Duration.ofSeconds(20)).GET();
        if (token != null) {
            req.header("Authorization", "Bearer " + token);
        }
        if (range != null) {
            req.header("Range", range);
        }
        return http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void fullDownloadMatchesSha() throws Exception {
        Issued u = issue(admin, device, packageId);

        HttpResponse<byte[]> res = download(u.id(), u.token(), null);

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Content-Type")).hasValueSatisfying(
                v -> assertThat(v).startsWith("application/octet-stream"));
        assertThat(res.headers().firstValue("Accept-Ranges")).contains("bytes");
        assertThat(res.headers().firstValueAsLong("Content-Length")).hasValue(firmware.length);
        assertThat(res.body()).isEqualTo(firmware);
        assertThat(sha256(res.body())).isEqualTo(sha256(firmware));
        // 下载不改升级状态（以设备进度为准）
        assertThat(jdbc.queryForObject("select state from device_ota_upgrade where id = ?", String.class, u.id()))
                .isEqualTo("NOTIFIED");
    }

    @Test
    void rangeAcrossChunkBoundaryMatchesFile() throws Exception {
        Issued u = issue(admin, device, packageId);

        HttpResponse<byte[]> res = download(u.id(), u.token(), "bytes=1048570-2097160");
        assertThat(res.statusCode()).isEqualTo(206);
        assertThat(res.headers().firstValue("Content-Range"))
                .contains("bytes 1048570-2097160/" + firmware.length);
        assertThat(res.body()).isEqualTo(Arrays.copyOfRange(firmware, 1048570, 2097161));

        // 断点续传：起点恰在块边界、到文件末尾（跨多块）
        HttpResponse<byte[]> resume = download(u.id(), u.token(), "bytes=" + MIB + "-");
        assertThat(resume.statusCode()).isEqualTo(206);
        assertThat(resume.body()).isEqualTo(Arrays.copyOfRange(firmware, MIB, firmware.length));

        // 多段按不支持返回 200 全文件
        HttpResponse<byte[]> multi = download(u.id(), u.token(), "bytes=0-1,5-6");
        assertThat(multi.statusCode()).isEqualTo(200);
        assertThat(multi.body()).isEqualTo(firmware);
    }

    @Test
    void openEndedRangeFromLastByte() throws Exception {
        Issued u = issue(admin, device, packageId);

        HttpResponse<byte[]> res = download(u.id(), u.token(), "bytes=" + (firmware.length - 1) + "-");
        assertThat(res.statusCode()).isEqualTo(206);
        assertThat(res.headers().firstValue("Content-Range"))
                .contains("bytes " + (firmware.length - 1) + "-" + (firmware.length - 1) + "/" + firmware.length);
        assertThat(res.body()).containsExactly(firmware[firmware.length - 1]);

        HttpResponse<byte[]> suffix = download(u.id(), u.token(), "bytes=-3");
        assertThat(suffix.statusCode()).isEqualTo(206);
        assertThat(suffix.body()).isEqualTo(Arrays.copyOfRange(firmware, firmware.length - 3, firmware.length));
    }

    @Test
    void unsatisfiableRangeIs416() throws Exception {
        Issued u = issue(admin, device, packageId);

        HttpResponse<byte[]> res = download(u.id(), u.token(), "bytes=" + firmware.length + "-");
        assertThat(res.statusCode()).isEqualTo(416);
        assertThat(res.headers().firstValue("Content-Range")).contains("bytes */" + firmware.length);
        assertThat(download(u.id(), u.token(), "bytes=9-3").statusCode()).isEqualTo(416);
    }

    @Test
    void wrongTokenIs404() throws Exception {
        Issued u = issue(admin, device, packageId);
        String wrong = u.token().substring(1) + (u.token().charAt(0) == 'A' ? "B" : "A");

        assertThat(download(u.id(), wrong, null).statusCode()).isEqualTo(404);
        assertThat(download("u-nonexistent", u.token(), null).statusCode()).isEqualTo(404);
        // 管理员的 JWT 不能代替令牌
        assertThat(download(u.id(), admin.substring("Bearer ".length()), null).statusCode()).isEqualTo(404);
    }

    @Test
    void missingTokenIs404() throws Exception {
        Issued u = issue(admin, device, packageId);

        assertThat(download(u.id(), null, null).statusCode()).isEqualTo(404);
        HttpResponse<byte[]> basic = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                        + "/api/v1/ota/download/" + u.id())).header("Authorization", "Basic " + u.token()).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(basic.statusCode()).isEqualTo(404);
    }

    @Test
    void otherTenantUpgradeIdWithItsTokenStillServesOnlyItsPackage() throws Exception {
        long tenantB = createTenant("otab");
        String adminB = bearer(login(createUser(tenantB, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        TestDevice deviceB = createDevice(tenantB, "ENABLED");
        presence.apply(deviceB.deviceKey(), true, System.currentTimeMillis(), "10.0.0.2");
        byte[] firmwareB = randomBytes(MIB + 11, 99);
        long packageB = upload(adminB, deviceB.productKey(), "9.9.9", firmwareB);
        Issued b = issue(adminB, deviceB, packageB);
        Issued a = issue(admin, device, packageId);

        // 令牌绑定升级：各自的 id + 令牌只拿到各自租户的包
        HttpResponse<byte[]> resB = download(b.id(), b.token(), null);
        assertThat(resB.statusCode()).isEqualTo(200);
        assertThat(resB.body()).isEqualTo(firmwareB);
        assertThat(download(a.id(), a.token(), null).body()).isEqualTo(firmware);
        // 交叉使用一律 404
        assertThat(download(a.id(), b.token(), null).statusCode()).isEqualTo(404);
        assertThat(download(b.id(), a.token(), null).statusCode()).isEqualTo(404);
    }

    @Test
    void cancelInvalidatesDownload() throws Exception {
        Issued u = issue(admin, device, packageId);
        assertThat(download(u.id(), u.token(), "bytes=0-0").statusCode()).isEqualTo(206);

        mvc.perform(post("/api/v1/devices/{dk}/ota-upgrades/{id}/cancel", device.deviceKey(), u.id())
                .header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());

        assertThat(download(u.id(), u.token(), null).statusCode()).isEqualTo(404);
    }

    @Test
    void supersededUpgradeTokenIs404() throws Exception {
        Issued first = issue(admin, device, packageId);
        Issued second = issue(admin, device, packageId);

        assertThat(download(first.id(), first.token(), null).statusCode()).isEqualTo(404);
        assertThat(download(second.id(), second.token(), "bytes=0-9").statusCode()).isEqualTo(206);
    }

    @Test
    void inProgressStillDownloads() throws Exception {
        Issued u = issue(admin, device, packageId);
        jdbc.update("update device_ota_upgrade set state = 'IN_PROGRESS', step = 'DOWNLOADING' where id = ?", u.id());

        assertThat(download(u.id(), u.token(), "bytes=0-9").statusCode()).isEqualTo(206);
    }

    @Test
    void expiredUpgradeIs404() throws Exception {
        Issued u = issue(admin, device, packageId);
        jdbc.update("update device_ota_upgrade set expires_at = now() - interval '1 second' where id = ?", u.id());

        assertThat(download(u.id(), u.token(), null).statusCode()).isEqualTo(404);
    }

    @Test
    void disabledDeviceIs404() throws Exception {
        Issued u = issue(admin, device, packageId);
        // 直接改库：升级仍为进行中，只靠下载时的设备状态检查拒绝
        jdbc.update("update device set status = 'DISABLED' where device_key = ?", device.deviceKey());

        assertThat(download(u.id(), u.token(), null).statusCode()).isEqualTo(404);
    }

    @Test
    void disabledTenantIs404() throws Exception {
        long tenantB = createTenant("otadis");
        String adminB = bearer(login(createUser(tenantB, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        TestDevice deviceB = createDevice(tenantB, "ENABLED");
        presence.apply(deviceB.deviceKey(), true, System.currentTimeMillis(), "10.0.0.3");
        long packageB = upload(adminB, deviceB.productKey(), "3.0.0", randomBytes(MIB / 2, 5));
        Issued u = issue(adminB, deviceB, packageB);
        assertThat(download(u.id(), u.token(), "bytes=0-0").statusCode()).isEqualTo(206);

        // 直接改库：升级与设备都保持原状，只靠下载时的租户状态检查拒绝
        jdbc.update("update tenant set status = 'DISABLED' where id = ?", tenantB);

        assertThat(download(u.id(), u.token(), null).statusCode()).isEqualTo(404);
    }

    @Test
    void readFailureMidStreamAbortsWithoutProblemJson() throws Exception {
        Issued u = issue(admin, device, packageId);
        // 先真实写出 64 KiB 并 flush（响应已提交），再模拟读库失败
        doAnswer(inv -> {
            OutputStream out = inv.getArgument(3);
            out.write(firmware, 0, 64 * 1024);
            out.flush();
            throw new DataRetrievalFailureException("simulated chunk read failure");
        }).when(store).read(anyLong(), anyLong(), anyLong(), any(OutputStream.class));

        assertThatThrownBy(() -> download(u.id(), u.token(), null)).isInstanceOf(IOException.class);

        // 用流式读取再看一次：拿到的只有固件前缀，后面没有追加 problem JSON，连接被中断
        HttpResponse<InputStream> res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                        + "/api/v1/ota/download/" + u.id())).header("Authorization", "Bearer " + u.token())
                .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(res.statusCode()).isEqualTo(200);
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        try (InputStream in = res.body()) {
            assertThatThrownBy(() -> in.transferTo(received)).isInstanceOf(IOException.class);
        }
        byte[] got = received.toByteArray();
        assertThat(got.length).isLessThanOrEqualTo(64 * 1024);
        assertThat(got).isEqualTo(Arrays.copyOf(firmware, got.length));
    }

    @Test
    void safeTruncatesAndStripsControlChars() {
        assertThat(OtaDownloadController.safe(null)).isNull();
        assertThat(OtaDownloadController.safe("u-1\r\nINFO fake")).isEqualTo("u-1??INFO fake");
        assertThat(OtaDownloadController.safe("x".repeat(100))).hasSize(64);
    }

    @Test
    void etagIsSha() throws Exception {
        Issued u = issue(admin, device, packageId);

        HttpResponse<byte[]> res = download(u.id(), u.token(), "bytes=0-0");
        assertThat(res.headers().firstValue("ETag")).contains("\"" + sha256(firmware) + "\"");
    }

    @Test
    void missingChunkMidStreamAbortsConnection() throws Exception {
        Issued u = issue(admin, device, packageId);
        // 第二块缺失（数据损坏）：已发出响应头与第一块后，不得以完整响应结束
        jdbc.update("delete from ota_package_chunk where package_id = ? and seq = 1", packageId);

        assertThatThrownBy(() -> download(u.id(), u.token(), null)).isInstanceOf(IOException.class);
    }
}
