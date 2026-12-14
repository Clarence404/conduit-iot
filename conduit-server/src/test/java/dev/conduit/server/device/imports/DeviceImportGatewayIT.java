package dev.conduit.server.device.imports;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 设备 CSV 导入的可选列 gatewayKey（V0.4-D）：导入即绑定网关；网关不存在 / 不是网关设备 / 目标产品本身是网关产品
 * 都报行错误，整批不创建；超过单台网关 200 台上限报行错误。
 */
class DeviceImportGatewayIT extends IntegrationTestBase {

    String auth;
    String meterProduct;
    String gatewayProduct;
    String gateway;
    String directDevice;

    @BeforeEach
    void setUp() throws Exception {
        auth = bearer(loginAsAdmin());
        meterProduct = product("导入电表", "DIRECT");
        gatewayProduct = product("导入网关", "GATEWAY");
        gateway = device(gatewayProduct);
        directDevice = device(meterProduct);
    }

    private String product(String name, String nodeType) throws Exception {
        return JsonPath.read(mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\",\"nodeType\":\"" + nodeType + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.productKey");
    }

    private String device(String productKey) throws Exception {
        return JsonPath.read(mvc.perform(post("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productKey\":\"" + productKey + "\",\"name\":\"设备\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.device.deviceKey");
    }

    private ResultActions upload(String product, String csv, boolean dryRun) throws Exception {
        return mvc.perform(multipart("/api/v1/device-imports")
                .file(new MockMultipartFile("file", "d.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8)))
                .param("productKey", product).param("dryRun", String.valueOf(dryRun))
                .header(HttpHeaders.AUTHORIZATION, auth));
    }

    @Test
    void importBindsDevicesToGateway() throws Exception {
        String csv = "name,gatewayKey\n电表A," + gateway + "\n电表B," + gateway + "\n电表C,\n";

        upload(meterProduct, csv, true).andExpect(status().isOk());
        String body = upload(meterProduct, csv, false).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        List<String> keys = JsonPath.read(body, "$.devices[*].deviceKey");
        assertThat(keys).hasSize(3);
        long gwId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, gateway);
        assertThat(jdbc.queryForObject("select count(*) from device where gateway_device_id = ?", Integer.class, gwId))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("select gateway_device_id from device where device_key = ?", Long.class,
                keys.get(2))).isNull();
    }

    @Test
    void unknownOrNonGatewayKeyIsRowError() throws Exception {
        String csv = "name,gatewayKey\n正常," + gateway + "\n网关不存在,no-such-gw\n不是网关," + directDevice + "\n";

        String body = upload(meterProduct, csv, true).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat((Integer) JsonPath.read(body, "$.valid")).isEqualTo(1);
        assertThat((List<Integer>) JsonPath.read(body, "$.errors[*].row")).containsExactly(3, 4);
        assertThat((List<String>) JsonPath.read(body, "$.errors[*].column")).containsOnly("gatewayKey");
        // 提交时有行错误整批不创建
        upload(meterProduct, csv, false).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("select count(*) from device d join product p on p.id = d.product_id "
                + "where p.product_key = ? and d.gateway_device_id is not null", Integer.class, meterProduct)).isZero();
    }

    @Test
    void gatewayProductCannotImportChildren() throws Exception {
        String body = upload(gatewayProduct, "name,gatewayKey\n网关乙," + gateway + "\n", true).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat((List<String>) JsonPath.read(body, "$.errors[*].column")).containsExactly("gatewayKey");
    }

    @Test
    void gatewayLimitCountsExistingAndImportedChildren() throws Exception {
        long gwId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, gateway);
        long tenant = defaultTenantId();
        long productId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, meterProduct);
        long siteId = jdbc.queryForObject("select id from site where tenant_id = ? and is_default", Long.class, tenant);
        jdbc.update("""
                insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status,
                                    gateway_device_id)
                select ?, ?, ?, 'imp' || g || ?, 'x', 'h', 's', 'ENABLED', ? from generate_series(1, 199) g
                """, tenant, productId, siteId, unique("k"), gwId);
        String csv = "name,gatewayKey\n第200台," + gateway + "\n第201台," + gateway + "\n";

        String body = upload(meterProduct, csv, true).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat((List<Integer>) JsonPath.read(body, "$.errors[*].row")).containsExactly(3);
        assertThat((Integer) JsonPath.read(body, "$.valid")).isEqualTo(1);
    }
}
