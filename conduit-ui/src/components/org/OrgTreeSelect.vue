<script setup lang="ts">
/**
 * 共享组织树形选择（V0.6-A spec 3.5）：工作台「调整归属」、仪表盘范围、组件范围共用。值为组织引用 {type, code}，
 * 「全租户」为 {type:'TENANT'}，清空为 null。
 * - 数据来自 GET /organization/tree，同一页面的多个实例共用一次请求（utils/orgScope.loadOrgTree 模块级缓存）；
 * - 占位项目（accessible=false）与不在 levels 内的节点 disabled：灰显、可展开、不可选，占位项目的编码从不作为范围发出；
 * - site 给定时只列该站点下的资产（不含站点本身与其他节点，也不提供「全租户」）；site 变化时若当前值是不属于新站点的资产，发出 null；
 * - 可见节点过多（400 TREE_TOO_LARGE）时改为远程搜索：按名称 / 编码过滤 /projects、/sites、/assets 列表（只取 levels 需要的列表，各取一次）。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { useLocaleRef } from '@/i18n'
import { assetApi, projectApi, siteApi } from '@/api/organization'
import { problemMessage } from '@/api/errors'
import type { AssetView, OrgNodeType, OrgRef, OrgTreeNode, ProjectView, SiteView } from '@/api/types'
import { loadOrgTree, orgRefKey, parseOrgRefKey } from '@/utils/orgScope'

const props = withDefaults(
  defineProps<{
    modelValue: OrgRef | null
    /** 可选层级（PROJECT / SITE / ASSET 的子集） */
    levels: OrgNodeType[]
    /** 是否提供「全租户」项 */
    allowTenant?: boolean
    /** 限定站点编码：只列该站点的资产 */
    site?: string
    placeholder?: string
    disabled?: boolean
  }>(),
  { allowTenant: false, site: undefined, placeholder: undefined, disabled: false },
)
const emit = defineEmits<{ 'update:modelValue': [value: OrgRef | null] }>()
const { t } = useI18n()
/** 占位文字：调用方未给时按当前语言取缺省 */
const placeholderText = computed(() => props.placeholder ?? t('org.selectScope'))

/** 树形下拉的一个选项；value 为 orgRefKey */
interface TreeOption {
  value: string
  label: string
  disabled: boolean
  /** 含后代的设备数；占位项目与「全租户」为 null */
  count: number | null
  children: TreeOption[]
}

/** 搜索模式的一个选项 */
interface SearchOption {
  value: string
  label: string
}

const TENANT_KEY = 'TENANT'
/** 搜索模式最多显示的条数 */
const SEARCH_LIMIT = 50

/** loading 加载树；tree 树形选择；search 树过大，远程搜索；error 加载失败可重试 */
const mode = ref<'loading' | 'tree' | 'search' | 'error'>('loading')
const nodes = ref<OrgTreeNode[]>([])
const errorText = ref('')

/** 把树节点转成下拉选项：占位项目与不可选层级 disabled，但保留子节点（可展开） */
function toOption(n: OrgTreeNode): TreeOption {
  return {
    value: orgRefKey({ type: n.type, code: n.code }),
    label: n.name,
    disabled: !n.accessible || !props.levels.includes(n.type),
    count: n.accessible ? n.deviceCount : null,
    children: n.children.map(toOption),
  }
}

/** 在树中找到指定编码的站点 */
function findSite(list: OrgTreeNode[], code: string): OrgTreeNode | undefined {
  for (const n of list) {
    if (n.type === 'SITE' && n.code === code) return n
    const hit = findSite(n.children, code)
    if (hit) return hit
  }
  return undefined
}

/** 树形选项：限定站点时只取该站点的资产子树；允许全租户时在最前加「全租户」 */
const treeData = computed<TreeOption[]>(() => {
  if (props.site) {
    return (findSite(nodes.value, props.site)?.children ?? []).filter((n) => n.type === 'ASSET').map(toOption)
  }
  const options = nodes.value.map(toOption)
  if (props.allowTenant) {
    options.unshift({ value: TENANT_KEY, label: t('org.tenantWide'), disabled: false, count: null, children: [] })
  }
  return options
})

/** 当前值是否为完整的引用：全租户，或带编码的项目 / 站点 / 资产（缺编码的视为未选） */
function isComplete(v: OrgRef | null): v is OrgRef {
  return Boolean(v && (v.type === 'TENANT' || v.code))
}

/** 当前值对应的键；null 或不完整的引用为空串（el-tree-select / el-select 按空值显示占位） */
const selectedKey = computed(() => (isComplete(props.modelValue) ? orgRefKey(props.modelValue) : ''))

/** 下拉值变化：键转回组织引用；清空为 null */
function onChange(key: string | null | undefined) {
  emit('update:modelValue', parseOrgRefKey(key ?? ''))
}

/** 树内筛选：按名称或编码（选项键含编码） */
function filterNode(query: string, data: Record<string, unknown>): boolean {
  if (!query) return true
  const q = query.toLowerCase()
  return String(data.label).toLowerCase().includes(q) || String(data.value).toLowerCase().includes(q)
}

/* ---------- 搜索模式 ---------- */

const searchOptions = ref<SearchOption[]>([])
const searching = ref(false)
/** 最近一次搜索的关键字；切换语言时按它重算结果文字 */
let searchedQuery: string | null = null
let projects: Promise<ProjectView[]> | null = null
let sites: Promise<SiteView[]> | null = null
let assets: Promise<AssetView[]> | null = null

/** 搜索结果的显示文字：「站点 · 名称（编码）」（按当前语言） */
function searchLabel(type: OrgNodeType, name: string, code: string): string {
  return t('org.searchResult', { type: t(`org.nodeType.${type}`), name, code })
}

/**
 * 远程搜索：只取 levels 需要的列表（限定站点时只取资产并按站点过滤），各列表在本实例内只请求一次；
 * 名称或编码包含关键字（不区分大小写）即命中，最多 SEARCH_LIMIT 条。失败时提示并清空结果。
 */
async function search(query: string): Promise<void> {
  const q = query.trim().toLowerCase()
  const hit = (name: string, code: string) => !q || name.toLowerCase().includes(q) || code.toLowerCase().includes(q)
  const wants = (t: OrgNodeType) => props.levels.includes(t) && (!props.site || t === 'ASSET')
  searching.value = true
  try {
    const [p, s, a] = await Promise.all([
      wants('PROJECT') ? (projects ??= projectApi.list()) : Promise.resolve([] as ProjectView[]),
      wants('SITE') ? (sites ??= siteApi.list()) : Promise.resolve([] as SiteView[]),
      wants('ASSET') ? (assets ??= assetApi.list()) : Promise.resolve([] as AssetView[]),
    ])
    const options: SearchOption[] = []
    const tenantLabel = t('org.tenantWide')
    if (props.allowTenant && !props.site && (!q || tenantLabel.toLowerCase().includes(q))) {
      options.push({ value: TENANT_KEY, label: tenantLabel })
    }
    for (const x of p) if (hit(x.name, x.code)) options.push({ value: orgRefKey({ type: 'PROJECT', code: x.code }), label: searchLabel('PROJECT', x.name, x.code) })
    for (const x of s) if (hit(x.name, x.code)) options.push({ value: orgRefKey({ type: 'SITE', code: x.code }), label: searchLabel('SITE', x.name, x.code) })
    for (const x of a) {
      if ((!props.site || x.siteCode === props.site) && hit(x.name, x.code)) {
        options.push({ value: orgRefKey({ type: 'ASSET', code: x.code }), label: searchLabel('ASSET', x.name, x.code) })
      }
    }
    searchOptions.value = options.slice(0, SEARCH_LIMIT)
    searchedQuery = query
  } catch (e) {
    // 失败的列表请求不缓存，下次搜索重试
    projects = sites = assets = null
    searchOptions.value = []
    ElMessage.error(problemMessage(e))
  } finally {
    searching.value = false
  }
}

/** 搜索下拉首次展开、尚无结果时先列出全部可选对象（前 SEARCH_LIMIT 条），不必先输入 */
function onSearchVisible(visible: boolean) {
  if (visible && !searchOptions.value.length && !searching.value) void search('')
}

/** 搜索模式实际渲染的选项：当前值不在结果中时补一项（显示编码），使已选值有文字 */
const selectOptions = computed<SearchOption[]>(() => {
  const key = selectedKey.value
  if (!key || searchOptions.value.some((o) => o.value === key)) return searchOptions.value
  const current = props.modelValue!
  const label = current.type === 'TENANT' ? t('org.tenantWide') : `${t(`org.nodeType.${current.type}`)} · ${current.code ?? ''}`
  return [...searchOptions.value, { value: key, label }]
})

/* ---------- 加载 ---------- */

/** 加载组织树（页面内共用缓存）：过大改为搜索模式，其他失败显示可重试的提示；加载后检查当前资产是否属于限定站点 */
async function load(): Promise<void> {
  mode.value = 'loading'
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
  // 加载期间限定站点可能已变：补做一次站点归属检查
  await checkSiteChange()
}

/** 在树中查找指定编码的资产是否位于 siteCode 站点之下 */
function assetInSiteTree(siteCode: string, assetCode: string): boolean {
  const key = orgRefKey({ type: 'ASSET', code: assetCode })
  const walk = (list: OrgTreeNode[]): boolean =>
    list.some((n) => orgRefKey({ type: n.type, code: n.code }) === key || walk(n.children))
  return walk(findSite(nodes.value, siteCode)?.children ?? [])
}

/**
 * 限定站点变化：当前值是资产且不属于新站点时清空（发出 null）。树模式按树判断；搜索模式按资产列表的 siteCode 判断
 * （列表未加载时先加载一次，加载失败则保守地清空）；树尚未加载完时由加载后的同一判断处理。
 */
async function checkSiteChange(): Promise<void> {
  const site = props.site
  const v = props.modelValue
  if (!site || !v || v.type !== 'ASSET' || !v.code) return
  let inside: boolean
  if (mode.value === 'tree') {
    inside = assetInSiteTree(site, v.code)
  } else if (mode.value === 'search') {
    try {
      inside = (await (assets ??= assetApi.list())).some((a) => a.code === v.code && a.siteCode === site)
    } catch {
      assets = null
      inside = false
    }
  } else {
    return
  }
  // 等待期间值或站点又变了：以最新一次为准，这次结果作废
  if (props.site === site && props.modelValue === v && !inside) emit('update:modelValue', null)
}

watch(
  () => props.site,
  () => {
    searchOptions.value = []
    void checkSiteChange()
  },
)

// 搜索结果的文字在查询时生成：语言变化后重新生成（列表已缓存，不重新请求）
watch(useLocaleRef(), () => {
  if (searchedQuery !== null && searchOptions.value.length) void search(searchedQuery)
})

onMounted(load)

defineExpose({ reload: load })
</script>

<template>
  <div class="org-tree-select">
    <el-select
      v-if="mode === 'search'"
      :model-value="selectedKey"
      filterable
      remote
      clearable
      :remote-method="search"
      :loading="searching"
      :placeholder="$t('org.searchPlaceholder', { placeholder: placeholderText })"
      :disabled="disabled"
      class="org-tree-select__control"
      @update:model-value="onChange"
      @visible-change="onSearchVisible"
    >
      <el-option v-for="o in selectOptions" :key="o.value" :label="o.label" :value="o.value" />
    </el-select>
    <div v-else-if="mode === 'error'" class="org-tree-select__error">
      <span>{{ $t('org.treeFailed', { error: errorText }) }}</span>
      <el-button link type="primary" @click="load">{{ $t('common.retry') }}</el-button>
    </div>
    <el-tree-select
      v-else
      :model-value="selectedKey"
      :data="treeData"
      node-key="value"
      :props="{ label: 'label', children: 'children', disabled: 'disabled' }"
      check-strictly
      :render-after-expand="false"
      filterable
      :filter-node-method="filterNode"
      clearable
      :loading="mode === 'loading'"
      :placeholder="placeholderText"
      :disabled="disabled"
      class="org-tree-select__control"
      @update:model-value="onChange"
    >
      <template #default="{ data }">
        <span class="org-tree-select__node" :class="{ 'is-disabled': data.disabled }">
          <span>{{ data.label }}</span>
          <span v-if="data.count !== null" class="org-tree-select__count">{{ data.count }}</span>
        </span>
      </template>
    </el-tree-select>
  </div>
</template>

<style scoped>
.org-tree-select,
.org-tree-select__control {
  width: 100%;
}

.org-tree-select__error {
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
  color: var(--el-color-danger);
  font-size: var(--el-font-size-small);
}

.org-tree-select__node {
  display: inline-flex;
  align-items: center;
  gap: var(--cd-space-2);
}

.org-tree-select__node.is-disabled {
  color: var(--el-text-color-placeholder);
}

.org-tree-select__count {
  color: var(--el-text-color-secondary);
  font-size: var(--el-font-size-extra-small);
}
</style>
