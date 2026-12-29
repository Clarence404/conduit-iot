package dev.conduit.server.collector;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 处理采集程序发来的报文（V1.1-B），由流水线在本批属性写库并确认之后逐条调用；租户取自可信身份。
 * 可恢复错误原样抛出，由流水线留待重投；重复处理没有副作用。
 */
@Component
public class CollectorUplinkHandler {

    private static final Logger log = LoggerFactory.getLogger(CollectorUplinkHandler.class);

    private final DeviceMapper devices;
    private final ProductMapper products;
    private final CollectorConfigs configs;
    private final CollectorDownlink downlink;
    private final CollectorStore store;

    public CollectorUplinkHandler(DeviceMapper devices, ProductMapper products, CollectorConfigs configs,
                                  CollectorDownlink downlink, CollectorStore store) {
        this.devices = devices;
        this.products = products;
        this.configs = configs;
        this.downlink = downlink;
        this.store = store;
    }

    /** 处理一条。 */
    public void handle(long tenantId, String gatewayKey, CollectorMessage message) {
        switch (message.method()) {
            case GET -> TenantContext.callAs(tenantId, () -> {
                sendConfig(gatewayKey, message.body().path("version").asText(null));
                return null;
            });
            case STATUS -> store.saveStatus(gatewayKey, message.body(), System.currentTimeMillis());
            case READ_RESULT -> store.finishRead(gatewayKey, message.body().path("id").asText(), message.body());
        }
    }

    /** 版本不同才发；停用的网关不发。 */
    private void sendConfig(String gatewayKey, String current) {
        Device gateway = devices.selectOne(new LambdaQueryWrapper<Device>().eq(Device::getDeviceKey, gatewayKey));
        if (gateway == null || !Device.ENABLED.equals(gateway.getStatus())) {
            return;
        }
        CollectorConfigs.Config config = configs.of(gateway.getId());
        if (config.version().equals(current)) {
            return;
        }
        if (config.tooLarge()) {
            log.warn("Collector configuration of gateway {} is too large to send ({} bytes)", gatewayKey,
                    config.payload().length());
            return;
        }
        downlink.send(products.selectById(gateway.getProductId()).getProductKey(), gatewayKey, config.payload());
        log.info("Collector configuration sent: gateway={} version={}", gatewayKey, config.version());
    }
}
