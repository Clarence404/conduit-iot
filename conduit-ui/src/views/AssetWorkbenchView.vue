<script setup lang="ts">
/**
 * 资产工作台（V0.6-A spec 3.3，路由 /assets，菜单「组织管理 → 资产」，需要 asset.read）：左栏组织树（AssetTreePanel），
 * 右栏为选中节点的头部（名称、类型、路径，链到「组织」页）、概览卡（NodeOverview：设备数、在线、停用、活跃告警）与设备表（NodeDevicesTable）。
 * - 选中节点同步到 query ?node=<TYPE>:<code>（router.replace），进入页面时从 query 还原；占位项目与找不到的节点视为未选，显示引导空状态；
 * - 有 device.manage 时可勾选设备「调整归属」（AssignDevicesDialog），成功后重新加载树计数、概览卡与表格；
 * - 页面可见时每 30 秒刷新概览卡与当前页数值（不刷新树与设备列表），页面隐藏时暂停、重新可见时立即刷新一次。
 * 「组织」页仍负责组织对象的增删改。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import { productApi } from '@/api/products'
import { problemMessage } from '@/api/errors'
import type { DeviceView, OrgNodeType, ProductView } from '@/api/types'
import { invalidateOrgTree, scopeParams } from '@/utils/orgScope'
import { usePermission } from '@/composables/usePermission'
import { createVisiblePoller } from '@/composables/usePolling'
import PageHeader from '@/components/PageHeader.vue'
import AssetTreePanel, { type SelectedNode } from '@/components/assets/AssetTreePanel.vue'
import NodeOverview from '@/components/assets/NodeOverview.vue'
import NodeDevicesTable from '@/components/assets/NodeDevicesTable.vue'
import AssignDevicesDialog from '@/components/assets/AssignDevicesDialog.vue'

/** 可见时概览卡与数值的刷新间隔 */
const REFRESH_MS = 30_000
const TYPE_LABELS: Record<OrgNodeType, string> = { PROJECT: '项目', SITE: '站点', ASSET: '资产' }

const route = useRoute()
const router = useRouter()
const { can, canReadAlarm } = usePermission()
const canManage = computed(() => can('device.manage'))

const treeRef = ref<InstanceType<typeof AssetTreePanel>>()
const overviewRef = ref<InstanceType<typeof NodeOverview>>()
const tableRef = ref<InstanceType<typeof NodeDevicesTable>>()

/** 选中节点的键，与 query ?node= 同步；写入时保留其他 query */
const nodeKey = computed<string | null>({
  get: () => (typeof route.query.node === 'string' && route.query.node ? route.query.node : null),
  set: (key) => {
    void router.replace({ query: { ...route.query, node: key ?? undefined } })
  },
})

/** 树面板解析出的选中节点；占位项目、找不到的节点为 null */
const selected = ref<SelectedNode | null>(null)
function onResolve(node: SelectedNode | null) {
  selected.value = node
}

/** 选中节点的范围参数（资产含后代） */
const scope = computed(() => (selected.value ? scopeParams(selected.value.ref) : {}))

const products = ref<ProductView[]>([])
/** 产品列表：设备表的产品名称与产品筛选（最多取 100 个）；失败只提示 */
async function loadProducts() {
  try {
    products.value = (await productApi.list(1, 100)).items
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/* ---------- 调整归属 ---------- */

const assignVisible = ref(false)
const assignDevices = ref<DeviceView[]>([])
function openAssign(devices: DeviceView[]) {
  assignDevices.value = devices
  assignVisible.value = true
}

/**
 * 重新加载树计数、概览卡与表格（调整归属后、点「刷新」），之后显式刷新当前页数值：
 * 表格只在设备或数值列变化时自动取值，重新加载出同一组设备时不会自动刷新。
 */
async function reloadAll(): Promise<void> {
  invalidateOrgTree()
  await Promise.all([treeRef.value?.reload(), overviewRef.value?.refresh(), tableRef.value?.reload()])
  await tableRef.value?.refreshValues()
}

/* ---------- 定时刷新 ---------- */

// 进入页面时各组件已自行加载：跳过轮询的第一次立即执行；之后每 30 秒、以及页面重新可见时刷新。
// 在后台打开（document.hidden）时 start() 不会立即执行，不能跳过：否则切回前台时的第一次刷新被吞掉
let skipFirst = true
const poller = createVisiblePoller(async () => {
  if (skipFirst) {
    skipFirst = false
    return
  }
  if (!selected.value) return
  await Promise.all([overviewRef.value?.refresh(), tableRef.value?.refreshValues()])
}, REFRESH_MS)

onMounted(() => {
  void loadProducts()
  skipFirst = !document.hidden
  poller.start()
})
onBeforeUnmount(() => poller.dispose())
</script>

<template>
  <div class="workbench">
    <PageHeader title="资产" subtitle="按项目、站点与资产查看设备概况与最新数值，批量调整设备归属；组织对象的增删改在「组织」页。">
      <template #actions>
        <el-button :icon="Refresh" @click="reloadAll">刷新</el-button>
      </template>
    </PageHeader>

    <div class="workbench__body">
      <aside class="cd-panel workbench__tree">
        <AssetTreePanel ref="treeRef" v-model="nodeKey" @resolve="onResolve" />
      </aside>

      <section class="workbench__main">
        <div v-if="!selected" class="cd-panel">
          <el-empty data-test="no-node" description="在左侧选择项目、站点或资产，查看其设备概况与最新数值">
            <el-button @click="router.push({ name: 'organization' })">查看组织</el-button>
          </el-empty>
        </div>
        <template v-else>
          <div class="cd-panel workbench__header" data-test="node-header">
            <div class="workbench__title">
              <el-tag size="small" effect="plain">{{ TYPE_LABELS[selected.type] }}</el-tag>
              <h3>{{ selected.name }}</h3>
              <span class="cd-muted">{{ selected.ref.code }}</span>
            </div>
            <div class="workbench__path">
              <el-breadcrumb separator="/">
                <el-breadcrumb-item v-for="(p, i) in selected.path" :key="i">{{ p }}</el-breadcrumb-item>
                <el-breadcrumb-item>{{ selected.name }}</el-breadcrumb-item>
              </el-breadcrumb>
              <router-link :to="{ name: 'organization' }">在「组织」页查看</router-link>
            </div>
          </div>
          <NodeOverview ref="overviewRef" :scope="scope" :show-alarms="canReadAlarm" />
          <div class="cd-panel" data-test="device-table">
            <NodeDevicesTable ref="tableRef" :scope="scope" :products="products" :can-manage="canManage" @assign="openAssign" />
          </div>
        </template>
      </section>
    </div>

    <AssignDevicesDialog v-if="canManage" v-model="assignVisible" :devices="assignDevices" @assigned="reloadAll" />
  </div>
</template>

<style scoped>
.workbench__body {
  display: grid;
  grid-template-columns: minmax(240px, 300px) minmax(0, 1fr);
  gap: var(--cd-space-4);
  align-items: start;
}

@media (max-width: 960px) {
  .workbench__body {
    grid-template-columns: minmax(0, 1fr);
  }
}

.workbench__tree {
  position: sticky;
  top: 0;
  max-height: calc(100vh - 160px);
  overflow: auto;
}

.workbench__main {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-4);
  min-width: 0;
}

.workbench__header {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-2);
}

.workbench__title {
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
}

.workbench__title h3 {
  margin: 0;
  color: var(--el-text-color-primary);
  font-size: var(--el-font-size-large);
}

.workbench__path {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-2);
  font-size: var(--el-font-size-small);
}
</style>
