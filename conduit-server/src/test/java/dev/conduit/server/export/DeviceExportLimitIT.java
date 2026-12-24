package dev.conduit.server.export;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.web.ConduitLocaleResolver;
import dev.conduit.server.web.ErrorMessages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 设备导出的行数上限与并发上限（V0.6-B spec 4.1）：上限注入为 2 行、并发 1（与 {@link AlarmExportIT} 同一配置，共用上下文）。
 * 独立租户 3 台设备：全部导出 400 {@code EXPORT_TOO_LARGE}（带 total、limit），按关键字缩到 1 台照常导出；名额被占时 429。
 */
@TestPropertySource(properties = {"conduit.export.max-rows=2", "conduit.export.max-concurrent=1"})
class DeviceExportLimitIT extends IntegrationTestBase {

    @Autowired
    ExportGate gate;

    @Autowired
    ErrorMessages messages;

    private long tenant;
    private String admin;
    private TestDevice one;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("dl-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        one = createDevice(tenant, "ENABLED");
        createDevice(tenant, "ENABLED");
        createDevice(tenant, "DISABLED");
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private MockHttpServletResponse export(String query) throws Exception {
        return mvc.perform(get("/api/v1/device-exports" + query).header(HttpHeaders.AUTHORIZATION, admin))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse export(String query, String language) throws Exception {
        return mvc.perform(get("/api/v1/device-exports" + query).header(HttpHeaders.AUTHORIZATION, admin)
                        .header(HttpHeaders.ACCEPT_LANGUAGE, language))
                .andReturn().getResponse();
    }

    /**
     * 国际化 A Review Focus 5：行数与上限原样输出，不加千分位（MessageFormat 默认会加）。中文与迁移前逐字相同，
     * total / limit 属性不变；接口实测 3 / 2，五位数经同一个目录与 problem 组装检查。
     */
    @Test
    void exportTooLargeNumbersVerbatim() throws Exception {
        MockHttpServletResponse zh = export("", "zh-CN");
        String zhBody = zh.getContentAsString(StandardCharsets.UTF_8);
        assertThat(zh.getStatus()).isEqualTo(400);
        assertThat(JsonPath.<String>read(zhBody, "$.code")).isEqualTo("EXPORT_TOO_LARGE");
        assertThat(JsonPath.<String>read(zhBody, "$.detail")).isEqualTo("导出行数 3 超过上限 2，请缩小筛选范围");
        MockHttpServletResponse en = export("", "en");
        String enBody = en.getContentAsString(StandardCharsets.UTF_8);
        assertThat(en.getStatus()).isEqualTo(400);
        assertThat(JsonPath.<String>read(enBody, "$.code")).isEqualTo("EXPORT_TOO_LARGE");
        assertThat(JsonPath.<String>read(enBody, "$.detail")).isEqualTo("Export of 3 rows exceeds the limit of 2; narrow the filters");
        assertThat(JsonPath.<Integer>read(enBody, "$.total")).isEqualTo(3);
        assertThat(JsonPath.<Integer>read(enBody, "$.limit")).isEqualTo(2);

        ProblemDetail big = messages.problem(ExportSupport.tooLarge(60000, 50000), ConduitLocaleResolver.ZH_CN);
        assertThat(big.getDetail()).isEqualTo("导出行数 60000 超过上限 50000，请缩小筛选范围").doesNotContain("60,000");
        assertThat(big.getProperties()).containsEntry("code", "EXPORT_TOO_LARGE")
                .containsEntry("total", 60000L).containsEntry("limit", 50000);
        assertThat(messages.problem(ExportSupport.tooLarge(60000, 50000), ConduitLocaleResolver.EN).getDetail())
                .isEqualTo("Export of 60000 rows exceeds the limit of 50000; narrow the filters");
    }

    @Test
    void overLimitIsRejectedBeforeAnyByte() throws Exception {
        MockHttpServletResponse r = export("");
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(r.getContentType()).contains("json");
        assertThat(r.getHeader("Content-Disposition")).isNull();
        String body = r.getContentAsString(StandardCharsets.UTF_8);
        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo("EXPORT_TOO_LARGE");
        assertThat(JsonPath.<Integer>read(body, "$.total")).isEqualTo(3);
        assertThat(JsonPath.<Integer>read(body, "$.limit")).isEqualTo(2);
        // 在线筛选走内存路径，同样按筛选后的台数判断（3 台都离线）
        MockHttpServletResponse offline = export("?online=false");
        assertThat(offline.getStatus()).isEqualTo(400);
        assertThat(JsonPath.<Integer>read(offline.getContentAsString(StandardCharsets.UTF_8), "$.total")).isEqualTo(3);
        // 缩小范围即可导出
        assertThat(export("?status=ENABLED&keyword=" + one.deviceKey()).getStatus()).isEqualTo(200);
    }

    @Test
    void secondConcurrentExportIsBusy() throws Exception {
        try (ExportGate.Permit held = gate.acquire()) {
            MockHttpServletResponse r = export("?keyword=" + one.deviceKey());
            assertThat(r.getStatus()).isEqualTo(429);
            assertThat(JsonPath.<String>read(r.getContentAsString(StandardCharsets.UTF_8), "$.code"))
                    .isEqualTo("EXPORT_BUSY");
        }
        assertThat(export("?keyword=" + one.deviceKey()).getStatus()).isEqualTo(200);
    }
}
