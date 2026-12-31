package dev.conduit.server.collector;

import dev.conduit.server.collector.OpcUaDtos.NodeSpec;
import dev.conduit.server.collector.OpcUaDtos.ServerSpec;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.ProductProperty;
import dev.conduit.server.web.ApiException;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** OPC UA 点表与连接的校验（V1.1-C，纯函数）。 */
final class OpcUaRules {

    static final int MAX_SERVERS = 20;
    static final int DEFAULT_PORT = 4840;
    private static final int MAX_NODE = 1024;
    private static final int MAX_NODE_KEY = 256;
    private static final Set<String> SECURITY = Set.of("NONE", "SIGN", "SIGN_AND_ENCRYPT");
    private static final Pattern URL = Pattern.compile(
            "opc\\.tcp://([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?)(?::(\\d{1,5}))?(/[^\\s\"\\\\\\p{Cntrl}]{0,200})?");
    /** 命名空间写编号或地址都行；标识种类 i 数字、s 文字、g GUID、b 字节串。 */
    private static final Pattern NODE = Pattern.compile("(?:ns=\\d{1,5};|nsu=[^;]+;)?(?:i=(?:\\d+|.*\\{id}.*)|[sgb]=.+)");
    private static final Pattern ACCOUNT = Pattern.compile("[A-Za-z0-9_]{1,32}");
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");

    private OpcUaRules() {
    }

    /**
     * 校验点表。
     *
     * @throws ApiException 400 INVALID_OPCUA_POINT（带 path 与行号）、TOO_MANY_OPCUA_POINTS
     */
    static List<NodeSpec> points(List<NodeSpec> points, Map<String, ProductProperty> properties) {
        if (points.size() > ModbusRules.MAX_POINTS) {
            throw ApiException.badRequest("TOO_MANY_OPCUA_POINTS", null, ModbusRules.MAX_POINTS);
        }
        Set<String> seen = new HashSet<>();
        NodeSpec[] out = new NodeSpec[points.size()];
        for (int i = 0; i < out.length; i++) {
            NodeSpec p = points.get(i);
            ProductProperty property = p == null || p.property() == null ? null : properties.get(p.property());
            if (property == null || property.getExpression() != null) {
                throw bad(i, "property", "property", p == null ? null : p.property());
            }
            if (!seen.add(p.property())) {
                throw bad(i, "property", "duplicate", p.property());
            }
            String node = p.node() == null ? "" : p.node().trim();
            if (node.length() > MAX_NODE || control(node) || !NODE.matcher(node).matches()) {
                throw bad(i, "node", "node", p.property());
            }
            DataType type = property.getDataType();
            boolean scaled = type != DataType.BOOL && type != DataType.TEXT;
            if (scaled && (p.scale() != null && (p.scale().signum() == 0 || ModbusRules.extreme(p.scale()))
                    || p.offset() != null && ModbusRules.extreme(p.offset()))) {
                throw bad(i, "scale", "scale", p.property());
            }
            out[i] = new NodeSpec(p.property(), node, scaled ? p.scale() : null, scaled ? p.offset() : null);
        }
        return List.of(out);
    }

    private static ApiException bad(int row, String field, String variant, String property) {
        return ApiException.badRequest("INVALID_OPCUA_POINT", variant, row + 1, property == null ? "" : property)
                .with("path", "points[" + row + "]." + field);
    }

    /**
     * 校验一个连接并补齐缺省值。
     *
     * @throws ApiException 400 INVALID_OPCUA_SERVER（带 path）
     */
    static ServerSpec server(ServerSpec s) {
        String name = s.name() == null ? "" : s.name().trim();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 64 || control(name)) {
            throw badServer("name");
        }
        Matcher url = URL.matcher(s.url() == null ? "" : s.url().trim());
        int port = url.matches() ? url.group(2) == null ? DEFAULT_PORT : Integer.parseInt(url.group(2)) : 0;
        if (port < 1 || port > 65535) {
            throw badServer("url");
        }
        String security = s.security() == null ? "SIGN_AND_ENCRYPT" : s.security();
        if (!SECURITY.contains(security)) {
            throw badServer("security");
        }
        String account = s.account() == null || s.account().isBlank() ? null : s.account().trim();
        if (account != null && !ACCOUNT.matcher(account).matches()) {
            throw badServer("account");
        }
        if (account != null && security.equals("NONE")) {
            throw ApiException.badRequest("INVALID_OPCUA_SERVER", "plainPassword").with("path", "account");
        }
        String fingerprint = s.fingerprint() == null || s.fingerprint().isBlank() || security.equals("NONE") ? null
                : s.fingerprint();
        if (fingerprint != null && !FINGERPRINT.matcher(fingerprint).matches()) {
            throw badServer("fingerprint");
        }
        return new ServerSpec(name, "opc.tcp://" + url.group(1) + ":" + port + (url.group(3) == null ? "" : url.group(3)),
                security, account, fingerprint);
    }

    private static ApiException badServer(String field) {
        return ApiException.badRequest("INVALID_OPCUA_SERVER", field).with("path", field);
    }

    /** 设备自己的标识，去掉首尾空格；没填为 null。 */
    static String nodeKey(String deviceKey, String nodeKey) {
        String v = nodeKey == null ? "" : nodeKey.trim();
        if (v.length() > MAX_NODE_KEY || control(v)) {
            throw ApiException.badRequest("INVALID_OPCUA_ADDRESS", "nodeKey", deviceKey);
        }
        return v.isEmpty() ? null : v;
    }

    /** 多久读一次，缺省 60 秒。 */
    static int interval(String deviceKey, Integer seconds) {
        int v = seconds == null ? 60 : seconds;
        if (v < 1 || v > 86400) {
            throw ApiException.badRequest("INVALID_OPCUA_ADDRESS", "interval", deviceKey);
        }
        return v;
    }

    /** 浏览用的节点：可以为空（最上层），不能有占位符。 */
    static String browseNode(String node) {
        if (node == null || node.isBlank()) {
            return null;
        }
        if (node.length() > MAX_NODE || control(node) || !NODE.matcher(node).matches()) {
            throw ApiException.badRequest("INVALID_OPCUA_NODE").with("path", "node");
        }
        return node;
    }

    private static boolean control(String s) {
        return s.chars().anyMatch(Character::isISOControl);
    }
}
