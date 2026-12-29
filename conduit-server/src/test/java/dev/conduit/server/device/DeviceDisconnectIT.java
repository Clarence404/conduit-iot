package dev.conduit.server.device;

import dev.conduit.common.command.DisconnectRequest;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.common.command.DownlinkDelivery;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 设备不再允许接入后请求断开连接（V0.8-D）：停用、重置密钥、退役、删除各写一条；启用与改名不写；
 * 停用租户断开它的全部设备，不涉及其他租户。
 */
class DeviceDisconnectIT extends IntegrationTestBase {

    @Autowired
    DownlinkBus downlink;

    final String group = unique("disconnect-it-");
    String auth;

    @BeforeEach
    void setUp() throws Exception {
        auth = bearer(loginAsAdmin());
        downlink.ensureGroup(group);
        requested(); // 跳过其他测试留下的条目
    }

    /** 读出自上次调用以来请求断开的全部设备 Key。 */
    private List<String> requested() {
        List<String> keys = new ArrayList<>();
        List<DownlinkDelivery> batch;
        while (!(batch = downlink.read(group, "it", 1000, Duration.ofMillis(100))).isEmpty()) {
            batch.stream().map(DownlinkDelivery::command)
                    .filter(c -> c.kind() == DownlinkCommand.Kind.DISCONNECT)
                    .forEach(c -> keys.addAll(DisconnectRequest.deviceKeys(c)));
        }
        return keys;
    }

    private void update(TestDevice d, String state) throws Exception {
        mvc.perform(put("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"改名\",\"status\":\"" + state + "\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void disablingDisconnectsButRenamingAndEnablingDoNot() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        update(d, "ENABLED");
        assertThat(requested()).isEmpty();
        update(d, "DISABLED");
        assertThat(requested()).containsExactly(d.deviceKey());
        update(d, "ENABLED");
        assertThat(requested()).isEmpty();
    }

    @Test
    void resettingRetiringAndDeletingDisconnect() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        mvc.perform(post("/api/v1/devices/{dk}/reset-secret", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());
        assertThat(requested()).containsExactly(d.deviceKey());
        mvc.perform(post("/api/v1/devices/{dk}/retire", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());
        assertThat(requested()).containsExactly(d.deviceKey());
        mvc.perform(delete("/api/v1/devices/{dk}", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());
        assertThat(requested()).containsExactly(d.deviceKey());
    }

    @Test
    void disablingATenantDisconnectsOnlyItsDevices() throws Exception {
        long tenant = createTenant("dc-");
        TestDevice a = createDevice(tenant, "ENABLED");
        TestDevice b = createDevice(tenant, "ENABLED");
        createDevice(defaultTenantId(), "ENABLED");
        String sys = bearer(loginAsPlatformAdmin());

        mvc.perform(post("/api/v1/platform/tenants/{c}/disable", tenantCode(tenant))
                .header(HttpHeaders.AUTHORIZATION, sys)).andExpect(status().is2xxSuccessful());
        assertThat(requested()).containsExactlyInAnyOrder(a.deviceKey(), b.deviceKey());
        mvc.perform(post("/api/v1/platform/tenants/{c}/enable", tenantCode(tenant))
                .header(HttpHeaders.AUTHORIZATION, sys)).andExpect(status().is2xxSuccessful());
        assertThat(requested()).isEmpty();
    }

    /** 连接参数取自部署配置：缺省只有明文端口，地址由前端取当前主机名；设备不存在 404。 */
    @Test
    void connectionParametersComeFromDeploymentSettings() throws Exception {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        mvc.perform(get("/api/v1/devices/{dk}/connection", d.deviceKey()).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"host\":null,\"port\":1883,\"tlsPort\":null}", true));
        mvc.perform(get("/api/v1/devices/{dk}/connection", unique("ghost")).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound());
    }
}
