package dev.conduit.server.organization;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 同一站点内资产树的计算（V0.6-A spec 3.2，由批量圈选移出共用）。资产后代在 Java 中展开而不用递归 CTE：
 * 现有 SQL 都经数据权限拦截器重新解析，递归 CTE 经过它没有先例，而单站点资产数有限。
 */
public final class AssetTree {

    private AssetTree() {
    }

    /**
     * 资产及其全部子孙资产的 id：含根、按 parent_id 广度优先；数据有环时也会终止。
     *
     * @param rootId 根资产 id
     * @param inSite 根所在站点的全部资产（只需 id 与 parentId）
     * @return 根在第一位的 id 列表（不可变）
     */
    public static List<Long> subtree(long rootId, List<Asset> inSite) {
        Map<Long, List<Long>> children = new HashMap<>();
        for (Asset a : inSite) {
            if (a.getParentId() != null) {
                children.computeIfAbsent(a.getParentId(), k -> new ArrayList<>()).add(a.getId());
            }
        }
        Set<Long> seen = new LinkedHashSet<>();
        Deque<Long> queue = new ArrayDeque<>();
        queue.add(rootId);
        while (!queue.isEmpty()) {
            Long id = queue.poll();
            if (seen.add(id)) {
                queue.addAll(children.getOrDefault(id, List.of()));
            }
        }
        return List.copyOf(seen);
    }
}
