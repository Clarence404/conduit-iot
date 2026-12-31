package dev.conduit.simulator;

import dev.conduit.collector.CollectorApplication;
import dev.conduit.collector.CollectorSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * 现场采集的演示：在本进程里开一组模拟的 Modbus 电表（V1.1-B，{@link ModbusMeters}，端口 {@value #PORT}）
 * 与一个模拟的 OPC UA 服务器（V1.1-C，{@link OpcUaPumps}，端口 {@value #OPCUA_PORT}），再用演示网关的身份运行真正的采集程序去读它们。平台上的演示地址因此是 127.0.0.1。
 */
final class CollectorDemo {

    /** 演示网关的产品（V42）。 */
    static final String PRODUCT = "Modbus 采集网关（演示）";
    static final int PORT = 1502;
    static final int OPCUA_PORT = 4850;
    private static final Logger log = LoggerFactory.getLogger(CollectorDemo.class);

    private CollectorDemo() {
    }

    /** 启动，立即返回；出错只影响这一项演示。 */
    static void start(List<DeviceCredentials> gateways, String mqttHost, int mqttPort) {
        if (gateways.isEmpty()) {
            return;
        }
        try {
            new ModbusMeters(PORT).start();
        } catch (IOException e) {
            log.warn("Cannot start the simulated Modbus meters on port {}: {}", PORT, e.toString());
            return;
        }
        try {
            new OpcUaPumps(OPCUA_PORT).start();
        } catch (Exception e) {
            // 只影响演示的水泵，电表照常
            log.warn("Cannot start the simulated OPC UA server on port {}: {}", OPCUA_PORT, e.toString());
        }
        for (DeviceCredentials g : gateways) {
            Thread t = new Thread(() -> {
                try {
                    Path data = Files.createTempDirectory("collector-" + g.deviceKey());
                    CollectorApplication.run(new CollectorSettings(mqttHost, mqttPort, false, "", g.productKey(),
                            g.deviceKey(), g.secret(), data, 64L * 1024 * 1024, Duration.ofDays(1),
                            java.util.Map.of()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    log.warn("Collector of gateway {} stopped: {}", g.deviceKey(), e.toString());
                }
            }, "collector-" + g.deviceKey());
            t.setDaemon(true);
            t.start();
        }
        log.info("Running {} collector(s) against simulated Modbus meters (port {}) and an OPC UA server (port {})",
                gateways.size(), PORT, OPCUA_PORT);
    }
}
