package dev.conduit.server.device;

import dev.conduit.server.product.AccessProtocol;
import dev.conduit.server.web.ApiException;

import java.util.Locale;

/**
 * 设备列表的筛选条件，全部可选（null 表示不筛选）。{@link #parse} 负责把请求里的原始字符串参数校验并转成强类型，
 * 非法值抛 400（ApiException），因此控制器不需要类级 {@code @Validated}。
 *
 * @param productKey  限定产品
 * @param keyword     名称或 deviceKey 模糊匹配
 * @param status      ENABLED、DISABLED 或 RETIRED（解析时不区分大小写，统一为大写）
 * @param online      在线状态；依赖 Redis
 * @param reported    最近上报情况；依赖 Redis
 * @param createdFrom 创建时间下界（毫秒，含）
 * @param createdTo   创建时间上界（毫秒，不含）
 * @param protocol    接入协议（V1.1-D）：设备最近一次实际用的，从没连过的按产品上选的；依赖 Redis
 * @param access      接入方式（V0.4-D）：DIRECT 没有网关（直连，含网关设备自身）、GATEWAY 经网关接入（已绑定网关）
 */
public record DeviceFilter(String productKey, String keyword, String status, Boolean online, Reported reported,
                           Long createdFrom, Long createdTo, Access access, AccessProtocol protocol) {

    /** 接入方式筛选：DIRECT 未绑定网关，GATEWAY 已绑定网关。 */
    public enum Access {
        DIRECT, GATEWAY
    }

    /** V0.4-D 之前的 7 参构造（不筛选接入方式）。 */
    public DeviceFilter(String productKey, String keyword, String status, Boolean online, Reported reported,
                        Long createdFrom, Long createdTo) {
        this(productKey, keyword, status, online, reported, createdFrom, createdTo, null, null);
    }

    /** 最近上报分类：RECENT 为一小时内有上报，STALE 为有上报但已超过一小时，NEVER 为从未上报。 */
    public enum Reported {
        RECENT, STALE, NEVER
    }

    /** 是否需要读取 Redis（online、reported 或 protocol 任一存在），决定走内存筛选路径还是纯数据库分页路径。 */
    public boolean needsRedis() {
        return online != null || reported != null || protocol != null;
    }

    /**
     * 解析并校验原始请求参数。空白字符串视同未提供。
     *
     * @throws ApiException 400：status / online / reported 取值非法，createdFrom / createdTo 不是整数，
     *                      或同时给出且 createdFrom 大于等于 createdTo
     */
    public static DeviceFilter parse(String productKey, String keyword, String status, String online,
                                     String reported, String createdFrom, String createdTo,
                                     String access, String protocol) {
        String st = blankToNull(status);
        if (st != null) {
            st = st.toUpperCase(Locale.ROOT);
        }
        if (st != null && !st.equals(Device.ENABLED) && !st.equals(Device.DISABLED)
                && !st.equals(Device.RETIRED)) {
            throw ApiException.badRequest("INVALID_REQUEST", "deviceStatusFilter");
        }
        Boolean on = null;
        String onlineParam = blankToNull(online);
        if (onlineParam != null) {
            if (onlineParam.equalsIgnoreCase("true")) {
                on = true;
            } else if (onlineParam.equalsIgnoreCase("false")) {
                on = false;
            } else {
                throw ApiException.badRequest("INVALID_REQUEST", "onlineFilter");
            }
        }
        Reported rep = null;
        String reportedParam = blankToNull(reported);
        if (reportedParam != null) {
            try {
                rep = Reported.valueOf(reportedParam.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("INVALID_REQUEST", "reportedFilter");
            }
        }
        Long from = parseMillis("createdFrom", createdFrom);
        Long to = parseMillis("createdTo", createdTo);
        Access acc = null;
        String accessParam = blankToNull(access);
        if (accessParam != null) {
            try {
                acc = Access.valueOf(accessParam.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("INVALID_REQUEST", "accessFilter");
            }
        }
        AccessProtocol proto = null;
        String protocolParam = blankToNull(protocol);
        if (protocolParam != null) {
            try {
                proto = AccessProtocol.valueOf(protocolParam.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("INVALID_REQUEST", "protocolFilter");
            }
        }
        if (from != null && to != null && from >= to) {
            throw ApiException.badRequest("INVALID_REQUEST", "createdRange");
        }
        return new DeviceFilter(blankToNull(productKey), blankToNull(keyword), st, on, rep, from, to, acc, proto);
    }

    /** 创建时间参数允许的最大毫秒值（9999-12-31T23:59:59.999Z），再大 PostgreSQL 无法表示，会变成 500。 */
    static final long MAX_MILLIS = 253402300799999L;

    /** 解析毫秒时间戳参数，必须是 0 到 {@link #MAX_MILLIS} 之间的整数，否则 400。 */
    private static Long parseMillis(String name, String value) {
        String v = blankToNull(value);
        if (v == null) {
            return null;
        }
        long millis;
        try {
            millis = Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("INVALID_REQUEST", "millisFormat", name);
        }
        if (millis < 0 || millis > MAX_MILLIS) {
            throw ApiException.badRequest("INVALID_REQUEST", "millisRange", name, MAX_MILLIS);
        }
        return millis;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
