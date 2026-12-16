package dev.conduit.server.export;

import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 只读授权模式（回退开关）下导出是读操作，照常放行（V0.6-B spec 4.1）。 */
@SpringBootTest(properties = "conduit.authorization.mode=read-only")
class ExportReadOnlyIT extends IntegrationTestBase {

    @Test
    void readOnlyModeAllowsExports() throws Exception {
        String token = bearer(loginAsAdmin());
        mvc.perform(get("/api/v1/device-exports").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk()).andExpect(header().string("Content-Type", "text/csv;charset=UTF-8"));
        mvc.perform(get("/api/v1/alarms/export").header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk()).andExpect(header().string("Content-Type", "text/csv;charset=UTF-8"));
    }
}
