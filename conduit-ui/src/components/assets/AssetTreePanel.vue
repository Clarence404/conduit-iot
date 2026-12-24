<script setup lang="ts">
/**
 * 资产工作台左栏（V0.6-A spec 3.3）：调用者可见的组织树（项目 → 站点 → 资产），节点显示名称与含后代的设备数。
 * - el-tree 懒渲染（展开后才渲染子节点），默认展开到站点；顶部搜索框按名称 / 编码过滤并展开命中路径；
 * - 占位项目（accessible=false，只因其下站点可见才出现）灰显、不显示计数、不可选、只能展开；出现在 query 中也不选中；
 * - 可见节点过多（400 TREE_TOO_LARGE）时不显示树，只显示搜索框：按名称 / 编码过滤 /projects、/sites、/assets 列表（各请求一次），点选结果即选中；
 * - v-model 为选中节点的键（"SITE:demo-site-1"，与 query ?node= 同形）；选中或树加载后发出 resolve（节点名称、类型、祖先路径），
 *   找不到或不可选时发出 null。数据来自 utils/orgScope.loadOrgTree（页面内共用缓存），reload 前由调用方先 invalidateOrgTree。
 */
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { ElTree } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { Search } from '@element-plus/icons-vue'
import { assetApi, projectApi, siteApi } from '@/api/organization'
import { problemMessage } from '@/api/errors'
import type { AssetView, OrgNodeType, OrgRef, OrgTreeNode, ProjectView, SiteView } from '@/api/types'
import { loadOrgTree, orgRefKey, parseOrgRefKey } from '@/utils/orgScope'

/** 选中节点的显示信息：引用、名称、类型与祖先名称（从项目起，不含自身；搜索模式为空） */
export interface SelectedNode {
  ref: OrgRef
  type: OrgNodeType
  name: string
  path: string[]
}

const { t } = useI18n()
const props = defineProps<{ modelValue: string | null }>()
const emit = defineEmits<{ 'update:modelValue': [key: string]; resolve: [node: SelectedNode | null] }>()

/** el-tree 的一个节点数据 */
interface TreeItem {
  key: string
  label: string
  code: string
  type: OrgNodeType
  accessible: boolean
  count: number | null
  children: TreeItem[]
}

/** 搜索模式的一条结果 */
interface SearchResult {
  key: string
  type: OrgNodeType
  name: string
  code: string
}

/** 搜索模式最多显示的结果数 */
const SEARCH_LIMIT = 50

/** loading 首次加载；tree 树；search 树过大退回搜索；error 加载失败可重试 */
const mode = ref<'loading' | 'tree' | 'search' | 'error'>('loading')
const nodes = ref<OrgTreeNode[]>([])
const errorText = ref('')
const keyword = ref('')
const treeRef = ref<InstanceType<typeof ElTree>>()

/** 树节点的悬停提示「类型：名称（编码）」 */
function nodeTitle(type: OrgNodeType, name: string, code: string): string {
  return t('assets.tree.nodeTitle', { type: t(`org.nodeType.${type}`), name, code })
}

function toItem(n: OrgTreeNode): TreeItem {
  return {
    key: orgRefKey({ type: n.type, code: n.code }),
    label: n.name,
    code: n.code,
    type: n.type,
    accessible: n.accessible,
    count: n.accessible ? n.deviceCount : null,
    children: n.children.map(toItem),
  }
}

const treeData = computed<TreeItem[]>(() => nodes.value.map(toItem))
/** 默认展开到站点：展开全部项目 */
const defaultExpanded = computed(() => treeData.value.map((p) => p.key))

/** 按名称或编码过滤（不区分大小写）；el-tree 会让命中节点的祖先可见并展开 */
function filterNode(value: string, data: Record<string, unknown>): boolean {
  if (!value) return true
  const q = value.trim().toLowerCase()
  return String(data.label).toLowerCase().includes(q) || String(data.code).toLowerCase().includes(q)
}

watch(keyword, (v) => treeRef.value?.filter(v))

/** 在树中查找节点，返回节点与祖先名称 */
function findInTree(key: string): { node: OrgTreeNode; path: string[] } | null {
  const walk = (list: OrgTreeNode[], path: string[]): { node: OrgTreeNode; path: string[] } | null => {
    for (const n of list) {
      if (orgRefKey({ type: n.type, code: n.code }) === key) return { node: n, path }
      const hit = walk(n.children, [...path, n.name])
      if (hit) return hit
    }
    return null
  }
  return walk(nodes.value, [])
}

/** 点击树节点：可选节点同步 v-model；占位项目只展开，并把高亮恢复为当前选中节点 */
function onNodeClick(data: TreeItem) {
  if (!data.accessible) {
    treeRef.value?.setCurrentKey(props.modelValue ?? undefined)
    return
  }
  if (data.key !== props.modelValue) emit('update:modelValue', data.key)
}

/* ---------- 搜索模式 ---------- */

const searchText = ref('')
const results = ref<SearchResult[]>([])
const searching = ref(false)
let projects: Promise<ProjectView[]> | null = null
let sites: Promise<SiteView[]> | null = null
let assets: Promise<AssetView[]> | null = null
/** 搜索模式下最近点选的结果，用于不经列表即可解析当前选中 */
let picked: SearchResult | null = null

/** 取三张组织列表（本组件内各请求一次；失败的不缓存，下次重试） */
async function lists(): Promise<SearchResult[]> {
  try {
    const [p, s, a] = await Promise.all([(projects ??= projectApi.list()), (sites ??= siteApi.list()), (assets ??= assetApi.list())])
    const r = (type: OrgNodeType, x: { name: string; code: string }): SearchResult => ({ key: orgRefKey({ type, code: x.code }), type, name: x.name, code: x.code })
    return [...p.map((x) => r('PROJECT', x)), ...s.map((x) => r('SITE', x)), ...a.map((x) => r('ASSET', x))]
  } catch (e) {
    projects = sites = assets = null
    throw e
  }
}

/** 按名称或编码过滤三张列表；关键字为空时不列结果 */
async function search(query: string): Promise<void> {
  const q = query.trim().toLowerCase()
  if (!q) {
    results.value = []
    return
  }
  searching.value = true
  errorText.value = ''
  try {
    const all = await lists()
    if (query !== searchText.value) return
    results.value = all.filter((x) => x.name.toLowerCase().includes(q) || x.code.toLowerCase().includes(q)).slice(0, SEARCH_LIMIT)
  } catch (e) {
    results.value = []
    errorText.value = problemMessage(e)
  } finally {
    searching.value = false
  }
}

watch(searchText, (v) => void search(v))

/** 点选搜索结果：同步 v-model 并立即发出 resolve */
function pick(r: SearchResult) {
  picked = r
  emit('update:modelValue', r.key)
  emit('resolve', { ref: { type: r.type, code: r.code }, type: r.type, name: r.name, path: [] })
}

/* ---------- 选中解析与加载 ---------- */

/** 按当前 v-model 解析选中节点并发出 resolve；树模式找树，搜索模式找最近点选或列表 */
async function resolveSelection(): Promise<void> {
  const key = props.modelValue
  const target = parseOrgRefKey(key)
  if (!key || !target || target.type === 'TENANT' || !target.code) {
    emit('resolve', null)
    return
  }
  if (mode.value === 'tree') {
    const hit = findInTree(key)
    treeRef.value?.setCurrentKey(hit?.node.accessible ? key : undefined)
    emit('resolve', hit && hit.node.accessible ? { ref: target, type: target.type, name: hit.node.name, path: hit.path } : null)
  } else if (mode.value === 'search') {
    if (picked?.key === key) return
    try {
      const hit = (await lists()).find((x) => x.key === key)
      if (props.modelValue !== key) return
      emit('resolve', hit ? { ref: target, type: target.type, name: hit.name, path: [] } : null)
    } catch {
      if (props.modelValue === key) emit('resolve', { ref: target, type: target.type, name: target.code, path: [] })
    }
  }
}

watch(() => props.modelValue, () => void resolveSelection())

/** 加载组织树：过大改为搜索模式，其他失败显示可重试的提示；之后解析当前选中并重新应用过滤 */
async function load(): Promise<void> {
  if (mode.value !== 'tree') mode.value = 'loading'
  errorText.value = ''
  try {
    const result = await loadOrgTree()
    if (result.kind === 'tooLarge') {
      mode.value = 'search'
    } else {
      nodes.value = result.view.nodes
      mode.value = 'tree'
    }
  } catch (e) {
    errorText.value = problemMessage(e)
    mode.value = 'error'
    return
  }
  await nextTick()
  if (mode.value === 'tree' && keyword.value) treeRef.value?.filter(keyword.value)
  await resolveSelection()
}

onMounted(load)

defineExpose({ reload: load })
</script>

<template>
  <div class="asset-tree">
    <el-skeleton v-if="mode === 'loading'" :rows="6" animated />
    <div v-else-if="mode === 'error'" class="asset-tree__error">
      <el-empty :description="$t('org.treeFailed', { error: errorText })" :image-size="64">
        <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
      </el-empty>
    </div>
    <template v-else-if="mode === 'search'">
      <div data-test="org-search">
        <el-input v-model="searchText" :prefix-icon="Search" clearable :placeholder="$t('assets.tree.searchPlaceholder')" />
      </div>
      <p class="asset-tree__hint">{{ $t('assets.tree.searchHint') }}</p>
      <p v-if="errorText" class="asset-tree__failed">{{ $t('assets.tree.searchFailed', { error: errorText }) }}</p>
      <div v-loading="searching" class="asset-tree__results">
        <button
          v-for="r in results"
          :key="r.key"
          type="button"
          data-test="search-result"
          class="asset-tree__result"
          :class="{ 'is-active': r.key === modelValue }"
          @click="pick(r)"
        >
          <el-tag size="small" effect="plain">{{ $t(`org.nodeType.${r.type}`) }}</el-tag>
          <span class="asset-tree__result-name">{{ r.name }}</span>
          <span class="cd-muted">{{ r.code }}</span>
        </button>
        <p v-if="searchText.trim() && !searching && !results.length && !errorText" class="asset-tree__hint">{{ $t('assets.tree.noMatch') }}</p>
      </div>
    </template>
    <template v-else>
      <div data-test="tree-filter">
        <el-input v-model="keyword" :prefix-icon="Search" clearable :placeholder="$t('assets.tree.filterPlaceholder')" />
      </div>
      <el-tree
        ref="treeRef"
        class="asset-tree__tree"
        :data="treeData"
        node-key="key"
        :props="{ label: 'label', children: 'children' }"
        :default-expanded-keys="defaultExpanded"
        :current-node-key="modelValue ?? undefined"
        highlight-current
        :filter-node-method="filterNode"
        @node-click="onNodeClick"
      >
        <template #default="{ data }">
          <span
            class="asset-tree__node"
            :class="{ 'is-placeholder': !data.accessible }"
            :title="data.accessible ? nodeTitle(data.type, data.label, data.code) : $t('assets.tree.placeholderTitle')"
          >
            <span class="asset-tree__label">{{ data.label }}</span>
            <span v-if="data.count !== null" data-test="node-count" class="asset-tree__count">{{ data.count }}</span>
          </span>
        </template>
        <template #empty>
          <el-empty :description="$t('assets.tree.empty')" :image-size="64" />
        </template>
      </el-tree>
    </template>
  </div>
</template>

<style scoped>
.asset-tree {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-2);
  min-height: 0;
}

.asset-tree__tree {
  overflow: auto;
}

.asset-tree__node {
  display: inline-flex;
  flex: 1;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-2);
  min-width: 0;
  padding-right: var(--cd-space-2);
}

.asset-tree__label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.asset-tree__node.is-placeholder {
  color: var(--el-text-color-placeholder);
  cursor: default;
}

.asset-tree__count {
  color: var(--el-text-color-secondary);
  font-size: var(--el-font-size-extra-small);
}

.asset-tree__hint,
.asset-tree__failed {
  margin: 0;
  font-size: var(--el-font-size-small);
  color: var(--el-text-color-secondary);
}

.asset-tree__failed {
  color: var(--el-color-danger);
}

.asset-tree__results {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-1);
  min-height: 40px;
}

.asset-tree__result {
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
  padding: var(--cd-space-1) var(--cd-space-2);
  border: 1px solid transparent;
  border-radius: var(--cd-radius);
  background: transparent;
  color: var(--el-text-color-primary);
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.asset-tree__result:hover,
.asset-tree__result.is-active {
  border-color: var(--el-color-primary-light-5);
  background: var(--el-color-primary-light-9);
}

.asset-tree__result-name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
