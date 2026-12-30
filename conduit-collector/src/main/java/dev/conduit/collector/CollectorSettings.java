package dev.conduit.collector;

import dev.conduit.collector.opcua.Account;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 采集程序的本地设置（V1.1-B）：现场只需要填平台地址、网关 Key 与密钥。
 * 来自程序目录下的 {@code collector.properties} 与同名环境变量，环境变量优先。
 *
 * @param host       平台 MQTT 地址
 * @param port       端口
 * @param tls        是否加密
 * @param caFile     自签证书的 CA 文件，空为用系统信任的
 * @param productKey 网关所属产品的 Key
 * @param deviceKey  网关的 Key
 * @param secret     网关的密钥
 * @param dataDir    本地数据目录
 * @param maxBytes   没发出去的数据最多占多少
 * @param maxAge     最多留多久
 * @param opcuaAccounts OPC UA 的登录账号，名称为大写；密码只留在现场（V1.1-C）
 */
public record CollectorSettings(String host, int port, boolean tls, String caFile, String productKey, String deviceKey,
                                String secret, Path dataDir, long maxBytes, Duration maxAge,
                                Map<String, Account> opcuaAccounts) {

    private static final Pattern ACCOUNT = Pattern.compile("COLLECTOR_OPCUA_([A-Za-z0-9_]{1,32})_USERNAME");

    /** 读取设置；缺必填项时抛出说明缺哪一项的异常。 */
    public static CollectorSettings load(Path file, Map<String, String> env) throws IOException {
        Map<String, String> values = new HashMap<>();
        if (Files.exists(file)) {
            Properties p = new Properties();
            try (Reader in = new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8)) {
                p.load(in);
            }
            p.stringPropertyNames().forEach(k -> values.put(k, p.getProperty(k).trim()));
        }
        env.forEach((k, v) -> {
            if (k.startsWith("COLLECTOR_") && !v.isBlank()) {
                values.put(k, v.trim());
            }
        });
        boolean tls = Boolean.parseBoolean(values.getOrDefault("COLLECTOR_MQTT_TLS", "false"));
        return new CollectorSettings(required(values, "COLLECTOR_MQTT_HOST"),
                Integer.parseInt(values.getOrDefault("COLLECTOR_MQTT_PORT", tls ? "8883" : "1883")), tls,
                values.getOrDefault("COLLECTOR_MQTT_CA_FILE", ""), required(values, "COLLECTOR_PRODUCT_KEY"),
                required(values, "COLLECTOR_DEVICE_KEY"), required(values, "COLLECTOR_DEVICE_SECRET"),
                Path.of(values.getOrDefault("COLLECTOR_DATA_DIR", "data")),
                Long.parseLong(values.getOrDefault("COLLECTOR_MAX_DATA_MB", "1024")) * 1024 * 1024,
                Duration.ofDays(Long.parseLong(values.getOrDefault("COLLECTOR_MAX_DATA_DAYS", "7"))), accounts(values));
    }

    /** 成对的 COLLECTOR_OPCUA_名称_USERNAME 与 _PASSWORD。 */
    private static Map<String, Account> accounts(Map<String, String> values) {
        Map<String, Account> out = new HashMap<>();
        values.forEach((k, v) -> {
            Matcher m = ACCOUNT.matcher(k);
            if (m.matches() && !v.isBlank()) {
                out.put(m.group(1).toUpperCase(Locale.ROOT),
                        new Account(v, values.getOrDefault("COLLECTOR_OPCUA_" + m.group(1) + "_PASSWORD", "")));
            }
        });
        return Map.copyOf(out);
    }

    private static String required(Map<String, String> values, String key) {
        String v = values.get(key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("Missing setting " + key + " (collector.properties or environment)");
        }
        return v;
    }

    /** 不含密钥，可以进日志。 */
    @Override
    public String toString() {
        return deviceKey + " at " + host + ":" + port + (tls ? " (TLS)" : "") + ", data in " + dataDir;
    }
}
