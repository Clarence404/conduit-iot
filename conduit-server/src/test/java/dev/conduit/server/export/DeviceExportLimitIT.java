package dev.conduit.server.export;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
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
