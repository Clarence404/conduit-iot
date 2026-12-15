package dev.conduit.common.device;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 设备 Key 的格式规则（纯函数，不查库），server 与 transport 共用：4～32 位，首字符字母或数字，其余可含下划线、点、连字符，
 * 且不得以 {@code conduit} 开头（不区分大小写，transport 自身 clientId 的保留前缀）。平台生成的 16 位小写字母数字 Key 同样满足。
 *
 * <p>server 的 {@code DeviceKeyPolicy} 在此之上再查保留表与唯一性；transport 拆分网关批量报文时只用这里的格式判断，
 * 拒绝明显非法的子设备 Key（拆分失败整条进死信 {@code INVALID_GATEWAY_BATCH}）。
 */
public final class DeviceKeyRules {

    /** 自定义 Key 的格式。 */
    private static final Pattern FORMAT = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{3,31}$");
    /** 平台保留前缀（transport 的 clientId 以它开头）。 */
    private static final String RESERVED_PREFIX = "conduit";

    private DeviceKeyRules() {
    }

    /**
     * 检查 Key 的格式与保留前缀。
     *
     * @return 违规说明（中文，可直接返回给用户）；合格为 null
     */
    public static String violation(String key) {
        if (key == null || !FORMAT.matcher(key).matches()) {
            return "设备 Key 须为 4～32 位，以字母或数字开头，只含字母、数字、下划线、点和连字符";
        }
        if (key.toLowerCase(Locale.ROOT).startsWith(RESERVED_PREFIX)) {
            return "设备 Key 不能以 conduit 开头（平台保留前缀）";
        }
        return null;
    }

    /** Key 是否合格（等价于 {@link #violation} 返回 null）。 */
    public static boolean isValid(String key) {
        return violation(key) == null;
    }
}
