package dev.conduit.server.device.imports;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.mqttauth.MqttAuthService;
import dev.conduit.server.support.IntegrationTestBase;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 设备 CSV 批量导入（shadow 授权模式，按旧路径矩阵）：整请求错误码、预览报告全部行错误、有错整批不创建、
 * 提交一次性返回可鉴权的密钥、并发冲突 409、只读身份 403。
 */
class DeviceImportApiIT extends IntegrationTestBase {

    @Autowired
    MqttAuthService mqttAuth;

    String auth;
    String productKey;

    @BeforeEach
    void setUp() throws Exception {
        auth = bearer(loginAsAdmin());
        productKey = createProduct("导入测试产品");
    }

    private String createProduct(String name) throws Exception {
        String body = mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.productKey");
    }

    private ResultActions upload(String token, String product, byte[] content, String dryRun) throws Exception {
        var request = multipart("/api/v1/device-imports")
                .file(new MockMultipartFile("file", "devices.csv", "text/csv", content))
                .header(HttpHeaders.AUTHORIZATION, token);
        if (product != null) {
            request.param("productKey", product);
        }
        if (dryRun != null) {
            request.param("dryRun", dryRun);
        }
        return mvc.perform(request);
    }

    private ResultActions upload(String csv, boolean dryRun) throws Exception {
        return upload(auth, productKey, csv.getBytes(StandardCharsets.UTF_8), String.valueOf(dryRun));
    }

    private int deviceCount(String product) {
        return jdbc.queryForObject("select count(*) from device d join product p on p.id = d.product_id "
                + "where p.product_key = ?", Integer.class, product);
    }

    @Test
    void unknownColumnIsRejected() throws Exception {
        upload("name,sitecod\nA,x\n", true)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNKNOWN_COLUMN"));
    }

    @Test
    void missingNameColumnIsRejected() throws Exception {
        upload("siteCode\ndefault\n", true)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_COLUMN"));
    }

    @Test
    void emptyFileAndHeaderOnlyFileAreRejected() throws Exception {
        upload("", true).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EMPTY_FILE"));
        upload("name\n\n", true).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("EMPTY_FILE"));
    }

    @Test
    void tooManyRowsIsRejectedButThousandIsAccepted() throws Exception {
        StringBuilder csv = new StringBuilder("name\n");
        for (int i = 1; i <= 1000; i++) {
            csv.append("设备").append(i).append('\n');
        }
        upload(csv.toString(), true).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1000))
                .andExpect(jsonPath("$.valid").value(1000));
        csv.append("设备1001\n");
        upload(csv.toString(), true).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_ROWS"));
    }

    @Test
    void fileOverOneMiBIsRejected() throws Exception {
        byte[] big = ("name\n" + "x".repeat(1024 * 1024)).getBytes(StandardCharsets.UTF_8);

        upload(auth, productKey, big, "true").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("FILE_TOO_LARGE"));
    }

    @Test
    void oneMiBLimitStillAppliesAfterMultipartLimitRaised() throws Exception {
        // multipart 上限为固件上传放宽到 65 MB 后，导入的 1 MiB 业务上限仍由接口自己判断
        byte[] big = ("name\n" + "x".repeat(3 * 1024 * 1024)).getBytes(StandardCharsets.UTF_8);

        upload(auth, productKey, big, "false").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("FILE_TOO_LARGE"));
    }

    @Test
    void invalidUtf8AndBadDryRunAndUnknownProduct() throws Exception {
        upload(auth, productKey, new byte[]{'n', 'a', 'm', 'e', '\n', (byte) 0xC3, (byte) 0x28}, "true")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_CSV"));
        upload(auth, productKey, "name\nA\n".getBytes(StandardCharsets.UTF_8), "maybe")
                .andExpect(status().isBadRequest());
        upload(auth, "no-such-product", "name\nA\n".getBytes(StandardCharsets.UTF_8), "true")
                .andExpect(status().isNotFound());
    }

    @Test
    void dryRunDefaultsToTrueAndCreatesNothing() throws Exception {
        upload(auth, productKey, "name\n预览设备\n".getBytes(StandardCharsets.UTF_8), null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.valid").value(1));

        assertThat(deviceCount(productKey)).isZero();
    }

    @Test
    void previewReportsEveryRowError() throws Exception {
        TestDevice foreign = createDevice(createTenant("imp-"), "ENABLED");
        TestDevice mine = createDevice(defaultTenantId(), "ENABLED");
        jdbc.update("insert into device_key_tombstone (device_key, tenant_id) values ('RESV-0001', ?)", defaultTenantId());
        long project = jdbc.queryForObject("select id from project where tenant_id = ? and is_default", Long.class,
                defaultTenantId());
        String siteA = unique("sa");
        String siteB = unique("sb");
        long siteAId = jdbc.queryForObject("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '一号站点') returning id",
                Long.class, defaultTenantId(), project, siteA);
        jdbc.update("insert into site(tenant_id, project_id, code, name) values (?, ?, ?, '二号站点')",
                defaultTenantId(), project, siteB);
        String assetCode = unique("as");
        jdbc.update("insert into asset(tenant_id, site_id, code, name, type) values (?, ?, ?, '一号资产', 'DEVICE_GROUP')",
                defaultTenantId(), siteAId, assetCode);

        String csv = "name,siteCode,assetCode,deviceKey\n"
                + "正常设备,,,NEW-0001\n"                                   // 2 合格
                + "x".repeat(129) + ",,,\n"                                 // 3 名称超长
                + "文件内重复,,,NEW-0001\n"                                  // 4 文件内重复
                + "他租户的Key,,," + foreign.deviceKey() + "\n"             // 5 他租户占用
                + "保留的Key,,,RESV-0001\n"                                  // 6 保留表
                + "资产不属于站点," + siteB + "," + assetCode + ",\n"        // 7 资产不属于站点
                + "站点不存在,no-such-site,,\n"                              // 8 站点不存在
                + "保留前缀,,,Conduit-x1\n"                                  // 9 conduit 前缀
                + "本租户占用,,," + mine.deviceKey() + "\n";                 // 10 本租户已有

        String body = upload(csv, true).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(9))
                .andExpect(jsonPath("$.valid").value(1))
                .andExpect(jsonPath("$.preview.length()").value(9))
                .andReturn().getResponse().getContentAsString();

        List<Integer> rows = JsonPath.read(body, "$.errors[*].row");
        List<String> columns = JsonPath.read(body, "$.errors[*].column");
        List<String> messages = JsonPath.read(body, "$.errors[*].message");
        assertThat(rows).containsExactly(3, 4, 5, 6, 7, 8, 9, 10);
        assertThat(columns).containsExactly("name", "deviceKey", "deviceKey", "deviceKey", "assetCode", "siteCode",
                "deviceKey", "deviceKey");
        assertThat(messages.get(1)).contains("重复");
        assertThat(messages.get(2)).isEqualTo("设备 Key 已被占用");
        assertThat(messages.get(3)).contains("保留");
        assertThat(messages.get(4)).contains("不属于");
        assertThat(messages.get(5)).isEqualTo("站点不存在或无权限");
        assertThat(messages.get(6)).contains("conduit");
        assertThat(messages.get(7)).isEqualTo("设备 Key 已被占用");
        // 不透露占用者所属租户
        assertThat(body).doesNotContain(tenantCode(foreign.tenantId()));
        assertThat(deviceCount(productKey)).isZero();
    }

    @Test
    void controlCharactersInNameAreRowErrors() throws Exception {
        upload("name\n\"坏" + (char) 0 + "名\"\n正常\n", true).andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(1))
                .andExpect(jsonPath("$.errors[0].row").value(2))
                .andExpect(jsonPath("$.errors[0].column").value("name"));
        upload("name\n\"坏" + (char) 0 + "名\"\n", false).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IMPORT_INVALID"));
    }

    @Test
    void commitWithErrorCreatesNothing() throws Exception {
        String csv = "name,siteCode\n合格设备,\n站点不存在,no-such-site\n";

        upload(csv, false).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IMPORT_INVALID"))
                .andExpect(jsonPath("$.errors[0].row").value(3))
                .andExpect(jsonPath("$.errors[0].column").value("siteCode"));

        assertThat(deviceCount(productKey)).isZero();
    }

    @Test
    void commitCreatesAllAndReturnsSecretsOnce() throws Exception {
        String customKey = "SN-" + unique("k");
        String csv = "name,siteCode,assetCode,deviceKey\n"
                + "一号电表,,," + customKey + "\n"
                + "二号电表,default,,\n"
                + "\"三号电表, 备用\",,,\n";

        String body = upload(csv, false).andExpect(status().isCreated())
                .andExpect(jsonPath("$.created").value(3))
                .andExpect(jsonPath("$.devices[0].deviceKey").value(customKey))
                .andExpect(jsonPath("$.devices[0].siteCode").value("default"))
                .andExpect(jsonPath("$.devices[1].deviceKey").value(Matchers.matchesPattern("[a-z0-9]{16}")))
                .andExpect(jsonPath("$.devices[2].name").value("三号电表, 备用"))
                .andReturn().getResponse().getContentAsString();

        assertThat(deviceCount(productKey)).isEqualTo(3);
        for (int i = 0; i < 3; i++) {
            String key = JsonPath.read(body, "$.devices[" + i + "].deviceKey");
            String secret = JsonPath.read(body, "$.devices[" + i + "].deviceSecret");
            assertThat(secret).matches("[a-z0-9]{32}");
            assertThat(mqttAuth.authenticate(key, key, secret).allow()).as("device %d can connect", i).isTrue();
            assertThat(jdbc.queryForObject("select secret_updated_at is not null from device where device_key = ?",
                    Boolean.class, key)).isTrue();
            // 之后查询设备不再返回密钥
            mvc.perform(get("/api/v1/devices/{dk}", key).header(HttpHeaders.AUTHORIZATION, auth))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.deviceSecret").doesNotExist());
        }
        // 同一个文件再导入一次：自定义 Key 已被占用，整批拒绝
        upload(csv, false).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("IMPORT_INVALID"));
        assertThat(deviceCount(productKey)).isEqualTo(3);
    }

    /**
     * 两个请求同时提交含同一个自定义 Key 的文件：都可能通过校验，唯一约束在提交时让后者整批回滚。
     * 竞争窗口很短，最多重试 10 轮（每轮换新 Key）直到观察到 409；任何一轮都只允许 201 / 409 / 400 三种结果，
     * 且每轮最终只有一台设备持有该 Key。
     */
    @Test
    void concurrentCommitReturns409() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            boolean saw409 = false;
            for (int attempt = 0; attempt < 10 && !saw409; attempt++) {
                String key = "RACE-" + unique("k");
                byte[] csv = ("name,deviceKey\n并发设备," + key + "\n").getBytes(StandardCharsets.UTF_8);
                CyclicBarrier barrier = new CyclicBarrier(2);
                List<Future<Integer>> results = new ArrayList<>();
                for (int t = 0; t < 2; t++) {
                    results.add(pool.submit(() -> {
                        barrier.await();
                        return upload(auth, productKey, csv, "false").andReturn().getResponse().getStatus();
                    }));
                }
                List<Integer> statuses = new ArrayList<>();
                for (Future<Integer> f : results) {
                    statuses.add(f.get());
                }
                assertThat(statuses).containsOnlyOnce(201);
                assertThat(statuses).anyMatch(s -> s == 409 || s == 400);
                assertThat(jdbc.queryForObject("select count(*) from device where device_key = ?", Integer.class, key))
                        .isEqualTo(1);
                saw409 = statuses.contains(409);
            }
            assertThat(saw409).as("在 10 轮竞争中至少观察到一次提交时的唯一约束冲突 409").isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void readOnlyIdentityIs403() throws Exception {
        String viewer = createUser(defaultTenantId(), Roles.TENANT_VIEWER, false);
        String token = bearer(login(viewer, TEST_PASSWORD));

        upload(token, productKey, "name\nA\n".getBytes(StandardCharsets.UTF_8), "true")
                .andExpect(status().isForbidden());
        assertThat(deviceCount(productKey)).isZero();
    }

    /** 预览的行错误说明按语言生成，column 不变（国际化 A）。 */
    @Test
    void rowErrorsLocalized() throws Exception {
        String csv = "name,deviceKey\n,NEW-LOC1\n";
        upload(csv, true).andExpect(status().isOk())
                .andExpect(jsonPath("$.errors[0].column").value("name"))
                .andExpect(jsonPath("$.errors[0].message").value("名称不能为空"));
        mvc.perform(multipart("/api/v1/device-imports")
                        .file(new MockMultipartFile("file", "devices.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8)))
                        .param("productKey", productKey).param("dryRun", "true")
                        .header(HttpHeaders.AUTHORIZATION, auth).header(HttpHeaders.ACCEPT_LANGUAGE, "en"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.errors[0].column").value("name"))
                .andExpect(jsonPath("$.errors[0].message").value("Name is required"));
    }

    /** 提交有行错误：400 IMPORT_INVALID，detail 与 errors[].message 均为英文。 */
    @Test
    void importInvalidEnglish() throws Exception {
        String csv = "name,deviceKey\n,Conduit-x1\n";
        mvc.perform(multipart("/api/v1/device-imports")
                        .file(new MockMultipartFile("file", "devices.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8)))
                        .param("productKey", productKey).param("dryRun", "false")
                        .header(HttpHeaders.AUTHORIZATION, auth).header(HttpHeaders.ACCEPT_LANGUAGE, "en"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IMPORT_INVALID"))
                .andExpect(jsonPath("$.errors[0].message").value("Name is required"))
                .andExpect(jsonPath("$.errors[1].message")
                        .value("Device key must not start with conduit (reserved platform prefix)"));
    }
}
