package dev.conduit.server.organization;

import java.util.List;

/** 组织树接口 {@code GET /api/v1/organization/tree} 的响应结构（V0.6-A spec 3.1）。 */
public final class OrganizationTreeDtos {

    private OrganizationTreeDtos() {
    }

    /**
     * 树上的一个节点：项目、站点或资产。
     *
     * @param type              PROJECT / SITE / ASSET
     * @param accessible        调用者能否按本节点筛选；只有占位项目（只因其站点可见才出现）为 false
     * @param assetType         资产类型，只有资产才有
     * @param status            状态；占位项目为 null
     * @param isDefault         是否默认项目 / 默认站点；资产与占位项目为 null
     * @param deviceCount       含全部后代的设备数（只算调用者有 device.read 的设备，含停用与退役）；占位项目为 null
     * @param directDeviceCount 直接挂在本节点的设备数（站点 = 不挂资产的设备，项目恒为 0）；占位项目为 null
     * @param children          子节点（项目 → 站点 → 资产 → 子资产）
     */
    public record TreeNode(String type, String code, String name, boolean accessible, String assetType, String status,
                           Boolean isDefault, Integer deviceCount, Integer directDeviceCount, List<TreeNode> children) {
    }

    /**
     * 整棵树。
     *
     * @param nodes     根节点（项目）
     * @param nodeCount 全部节点数（项目 + 站点 + 资产，含占位项目）
     */
    public record OrganizationTreeView(List<TreeNode> nodes, int nodeCount) {
    }
}
