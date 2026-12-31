package dev.conduit.collector.opcua;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.collector.poll.ReadError;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExpandedNodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.NodeClass;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseResult;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ViewDescription;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

/** 浏览一个节点的下一层（V1.1-C），供平台页面选点。只列对象与变量，变量附带当前值与类型。 */
final class OpcUaBrowser {

    /** 一次返回的条数；更多的由页面用 offset 再取。 */
    static final int PAGE = 500;
    /** 一层最多翻到这么深，防止异常的服务器无限返回。 */
    private static final int MAX_CHILDREN = 20_000;
    private static final int MAX_TEXT = 200;

    private OpcUaBrowser() {
    }

    /**
     * 浏览。
     *
     * @param node   从哪个节点开始，空为根下的 Objects
     * @param offset 跳过前多少个
     * @param body   结果写入 {@code nodes} 与 {@code more}
     */
    static void browse(OpcUaConnection connection, String node, int offset, ObjectNode body) throws OpcUaException {
        OpcUaClient client = connection.connected();
        NodeId from = node == null || node.isEmpty() ? NodeIds.ObjectsFolder : connection.resolve(node);
        if (from == null) {
            throw new OpcUaException(ReadError.NODE_NOT_FOUND, node);
        }
        List<ReferenceDescription> all = children(connection, client, from, offset + PAGE + 1);
        List<ReferenceDescription> page = all.subList(Math.min(offset, all.size()), Math.min(all.size(), offset + PAGE));
        List<String> ids = page.stream().map(r -> text(connection, r.getNodeId())).toList();
        boolean[] expandable = expandable(connection, client, page);
        Map<Integer, DataValue> values = values(connection, page, ids);
        ArrayNode nodes = body.putArray("nodes");
        for (int i = 0; i < page.size(); i++) {
            ReferenceDescription r = page.get(i);
            ObjectNode n = nodes.addObject().put("node", ids.get(i)).put("name", name(r))
                    .put("variable", r.getNodeClass() == NodeClass.Variable).put("children", expandable[i]);
            DataValue v = values.get(i);
            if (v != null) {
                describe(v, n);
            }
        }
        body.put("more", all.size() > offset + PAGE);
    }

    private static List<ReferenceDescription> children(OpcUaConnection connection, OpcUaClient client, NodeId from,
                                                       int wanted) throws OpcUaException {
        // 按节点去重：同一个节点可能被几种引用指到
        Map<String, ReferenceDescription> out = new LinkedHashMap<>();
        BrowseResult r = connection.call(client.browseAsync(description(from)));
        if (r.getStatusCode() != null && r.getStatusCode().isBad()) {
            ReadError reason = ValueDecoder.reason(r.getStatusCode());
            throw new OpcUaException(reason == ReadError.BAD_QUALITY ? ReadError.DEVICE_ERROR : reason, null);
        }
        while (true) {
            if (r.getReferences() != null) {
                for (ReferenceDescription d : r.getReferences()) {
                    if (shown(d)) {
                        out.putIfAbsent(text(connection, d.getNodeId()), d);
                    }
                }
            }
            ByteString next = r.getContinuationPoint();
            if (next == null || next.isNullOrEmpty()) {
                return new ArrayList<>(out.values());
            }
            boolean enough = out.size() >= Math.min(wanted, MAX_CHILDREN);
            // 够了也要告诉服务器不再继续，它能同时记住的浏览位置很少
            BrowseResult[] more = connection.call(client.browseNextAsync(enough, List.of(next))).getResults();
            if (enough || more == null || more.length == 0) {
                return new ArrayList<>(out.values());
            }
            r = more[0];
        }
    }

    private static BrowseDescription description(NodeId node) {
        return new BrowseDescription(node, BrowseDirection.Forward, NodeIds.HierarchicalReferences, true,
                uint(NodeClass.Object.getValue() | NodeClass.Variable.getValue()), uint(63));
    }

    /** 不列属性（如量程、单位）与标准自带的节点（命名空间 0：服务器诊断信息等），现场的数据不会在那里。 */
    private static boolean shown(ReferenceDescription d) {
        return !NodeIds.HasProperty.equals(d.getReferenceTypeId()) && (d.getNodeId().getNamespaceIndex() == null
                || d.getNodeId().getNamespaceIndex().intValue() != 0);
    }

    /** 哪些还有下一层；有的服务器对一次浏览的节点数限制很严，查不出时当作有。 */
    private static boolean[] expandable(OpcUaConnection connection, OpcUaClient client, List<ReferenceDescription> page) {
        boolean[] out = new boolean[page.size()];
        java.util.Arrays.fill(out, true);
        int batch = connection.browseBatch();
        ViewDescription view = new ViewDescription(NodeId.NULL_VALUE, DateTime.MIN_VALUE, uint(0));
        for (int from = 0; from < out.length; from += batch) {
            List<BrowseDescription> asked = page.subList(from, Math.min(out.length, from + batch)).stream()
                    .map(r -> description(r.getNodeId().toNodeId(connection.namespaces()).orElse(NodeId.NULL_VALUE))).toList();
            try {
                BrowseResult[] results = connection.call(client.browseAsync(view, uint(20), asked)).getResults();
                List<ByteString> open = new ArrayList<>();
                for (int i = 0; results != null && i < Math.min(results.length, asked.size()); i++) {
                    ReferenceDescription[] refs = results[i].getReferences();
                    if (results[i].getStatusCode() != null && results[i].getStatusCode().isBad()) {
                        continue;
                    }
                    boolean more = results[i].getContinuationPoint() != null && !results[i].getContinuationPoint().isNullOrEmpty();
                    out[from + i] = more || refs != null && java.util.Arrays.stream(refs).anyMatch(OpcUaBrowser::shown);
                    if (more) {
                        open.add(results[i].getContinuationPoint());
                    }
                }
                if (!open.isEmpty()) {
                    connection.call(client.browseNextAsync(true, open));
                }
            } catch (OpcUaException e) {
                return out;
            }
        }
        return out;
    }

    /** 变量的当前值；读不到不影响浏览。 */
    private static Map<Integer, DataValue> values(OpcUaConnection connection, List<ReferenceDescription> page, List<String> ids) {
        List<Integer> variables = new ArrayList<>();
        for (int i = 0; i < page.size(); i++) {
            if (page.get(i).getNodeClass() == NodeClass.Variable) {
                variables.add(i);
            }
        }
        Map<Integer, DataValue> out = new LinkedHashMap<>();
        if (variables.isEmpty()) {
            return out;
        }
        try {
            List<DataValue> read = connection.read(variables.stream().map(ids::get).toList());
            for (int i = 0; i < variables.size(); i++) {
                out.put(variables.get(i), read.get(i));
            }
        } catch (OpcUaException e) {
            return Map.of();
        }
        return out;
    }

    /** 写入类型、值与质量。 */
    static void describe(DataValue v, ObjectNode n) {
        Object raw = v.getValue() == null ? null : v.getValue().getValue();
        if (raw != null) {
            n.put("type", raw.getClass().isArray() ? raw.getClass().getComponentType().getSimpleName() + "[]"
                    : raw.getClass().getSimpleName());
        }
        Object plain = ValueDecoder.plain(raw);
        if (plain != null) {
            n.put("raw", plain instanceof java.math.BigDecimal d ? d.toPlainString() : cut(plain.toString()));
        }
        if (v.getStatusCode() != null && !v.getStatusCode().isGood()) {
            n.put("quality", quality(v));
        }
        if (v.getSourceTime() != null && v.getSourceTime().isValid() && v.getSourceTime().getJavaTime() > 0) {
            n.put("sourceTime", v.getSourceTime().getJavaTime());
        }
    }

    private static String quality(DataValue v) {
        long code = v.getStatusCode().getValue();
        return org.eclipse.milo.opcua.stack.core.StatusCodes.lookup(code & 0xFFFF0000L).map(n -> n[0])
                .orElse(Long.toHexString(code));
    }

    private static String name(ReferenceDescription r) {
        String display = r.getDisplayName() == null ? null : r.getDisplayName().getText();
        return cut(display != null && !display.isEmpty() ? display
                : r.getBrowseName() == null ? "" : String.valueOf(r.getBrowseName().getName()));
    }

    private static String cut(String s) {
        return s.length() <= MAX_TEXT ? s : s.substring(0, MAX_TEXT);
    }

    /** 写成带命名空间地址的形式：编号在有的服务器重启后会变，地址不会。 */
    static String text(OpcUaConnection connection, ExpandedNodeId id) {
        NodeId local = id.toNodeId(connection.namespaces()).orElse(null);
        if (local == null || local.getNamespaceIndex().intValue() == 0) {
            return local == null ? id.toParseableString() : local.toParseableString();
        }
        String uri = connection.namespaces().get(local.getNamespaceIndex());
        if (uri == null) {
            return local.toParseableString();
        }
        String text = local.toParseableString();
        return "nsu=" + uri.replace("%", "%25").replace(";", "%3B") + text.substring(text.indexOf(';'));
    }
}
