package dev.conduit.server.organization;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link AssetTree#subtree}：含根、广度优先、覆盖 8 层嵌套，叶子只含自身。 */
class AssetTreeTest {

    private static Asset asset(long id, Long parent) {
        Asset a = new Asset();
        a.setId(id);
        a.setParentId(parent);
        return a;
    }

    @Test
    void subtreeIncludesRootAndEightLevels() {
        // 1 → 2 → … → 8 的链，另在 2 下挂 20（第 3 层），以及与之无关的根 100 → 101
        List<Asset> site = new ArrayList<>();
        site.add(asset(1, null));
        for (long i = 2; i <= 8; i++) {
            site.add(asset(i, i - 1));
        }
        site.add(asset(20, 2L));
        site.add(asset(100, null));
        site.add(asset(101, 100L));

        List<Long> all = AssetTree.subtree(1, site);
        assertThat(all).containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 20L);
        assertThat(all.getFirst()).isEqualTo(1L);
        // 广度优先：第 3 层的 20 在第 4 层的 4 之前
        assertThat(all.indexOf(20L)).isLessThan(all.indexOf(4L));
        assertThat(AssetTree.subtree(5, site)).containsExactly(5L, 6L, 7L, 8L);
    }

    @Test
    void subtreeOfLeafIsItself() {
        List<Asset> site = List.of(asset(1, null), asset(2, 1L));
        assertThat(AssetTree.subtree(2, site)).containsExactly(2L);
        // 有环的数据也会终止
        assertThat(AssetTree.subtree(7, List.of(asset(7, 8L), asset(8, 7L)))).containsExactlyInAnyOrder(7L, 8L);
    }
}
