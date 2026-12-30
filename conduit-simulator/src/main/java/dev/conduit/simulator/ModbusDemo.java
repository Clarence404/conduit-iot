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
 * Modbus 采集的演示（V1.1-B）：在本进程里开一个模拟的 Modbus 设备（{@link ModbusMeters}，端口 {@value #PORT}），
 * 再用演示网关的身份运行真正的采集程序去读它。平台上的演示地址因此是 127.0.0.1。
 */
final class ModbusDemo {

    /** 演示网关的产品（V42）。 */
    static final String PRODUCT = "Modbus 采集网关（演示）";
    static final int PORT = 1502;
    private static final Logger log = LoggerFactory.getLogger(ModbusDemo.class);

    private ModbusDemo() {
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
        log.info("Running {} Modbus collector(s) against simulated meters on port {}", gateways.size(), PORT);
    }
}
