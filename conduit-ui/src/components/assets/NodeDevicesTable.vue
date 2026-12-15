<script setup lang="ts">
/**
 * 资产工作台设备表（V0.6-A spec 3.3）：选中节点范围内的设备（GET /devices?<范围>，资产含后代），服务端分页（useTable，每页 10 条），
 * 列：名称（链到详情）、Key、产品、在线、最后上报、站点 / 资产，外加最多 4 个「数值列」。
 * - 数值列只在表格内只有一个产品时可选：按产品筛选了，或未筛选但全部设备都在当前页且属于同一产品；多个产品时提示先按产品筛选。
 *   选择按产品存 localStorage（utils/assetColumns），物模型里已删除 / 改名的已存列静默丢弃，也不为它们请求最新值；
 * - 数值来自 POST /telemetry/latest/batch（当前页设备，一次请求），按单位与小数位格式化、枚举显示文字；null 或查不到的设备显示「—」，0 照常显示；
 *   请求失败时数值列显示「—」并提示，不影响表格；
 * - canManage 时有勾选列与「调整归属」按钮，点击发出 assign（勾选的设备），对话框由工作台负责。
 * 暴露 reload（重新加载当前页）、refreshValues（只刷新当前页数值，供工作台每 30 秒调用）。
 */
import { computed, reactive, ref, watch } from 'vue'
import { deviceApi } from '@/api/devices'
import { thingModelApi } from '@/api/thingModel'
import { telemetryApi } from '@/api/telemetry'
import type { DeviceView, LatestBatchValue, ProductView, PropertyView } from '@/api/types'
import type { ScopeParams } from '@/utils/orgScope'
import { loadColumns, MAX_VALUE_COLUMNS, saveColumns } from '@/utils/assetColumns'
import { formatValue } from '@/utils/connection'
import { PAGE_SIZES } from '@/utils/pagination'
import { createRequestSeq } from '@/utils/requestSeq'
import { useTable } from '@/composables/useTable'
import FilterBar from '@/components/FilterBar.vue'
import OnlineDot from '@/components/OnlineDot.vue'
import RelativeTime from '@/components/RelativeTime.vue'

const props = defineProps<{ scope: ScopeParams; products: ProductView[]; canManage: boolean }>()
const emit = defineEmits<{ assign: [devices: DeviceView[]] }>()

const productNames = computed(() => new Map(props.products.map((p) => [p.productKey, p.name])))

/* ---------- 筛选与分页 ---------- */

// 输入中的筛选；点「查询」才复制到 applied
const productKey = ref('')
const keyword = ref('')
const applied = reactive({ productKey: '', keyword: '' })
const selected = ref<DeviceView[]>([])
const filtered = ref(false)

const { items, total, page, size, loading, loaded, failed, load, search: searchPage, onSizeChange, onPageChange } = useTable<DeviceView>((p, s) =>
  deviceApi.list({
    ...props.scope,
    ...(applied.productKey ? { productKey: applied.productKey } : {}),
    ...(applied.keyword ? { keyword: applied.keyword } : {}),
    page: p,
    size: s,
  }),
)

/** 应用筛选并回到第 1 页 */
function search(): Promise<void> {
  keyword.value = keyword.value.trim()
  applied.productKey = productKey.value
  applied.keyword = keyword.value
  filtered.value = Boolean(applied.productKey || applied.keyword)
  return searchPage()
}

/** 清空筛选并回到第 1 页 */
function reset(): Promise<void> {
  productKey.value = ''
  keyword.value = ''
  return search()
}

// 范围变化（选了别的节点）：清空勾选，回到第 1 页（保留产品筛选，同一产品的数值列跨节点可用）
watch(
  () => JSON.stringify(props.scope),
  () => {
    selected.value = []
    void search()
  },
  { immediate: true },
)

/* ---------- 勾选与调整归属 ---------- */

function onSelectionChange(rows: DeviceView[]) {
  selected.value = rows
}

/** 重新加载当前页（调整归属后）：清空勾选 */
function reload(): Promise<void> {
  selected.value = []
  return load()
}

/* ---------- 数值列 ---------- */

/** 表格内唯一的产品：按产品筛选了，或全部设备都在本页且属于同一产品；否则 null */
const tableProduct = computed<string | null>(() => {
  if (applied.productKey) return applied.productKey
  const keys = new Set(items.value.map((d) => d.productKey))
  return keys.size === 1 && total.value === items.value.length ? [...keys][0]! : null
})

/** 表格里出现了多个产品（提示先按产品筛选） */
const multipleProducts = computed(() => !tableProduct.value && items.value.length > 0)

const modelCache = new Map<string, PropertyView[]>()
const model = ref<PropertyView[]>([])
const modelFailed = ref(false)
/** 已选数值列及其所属产品：只有所属产品等于当前唯一产品时生效，切换产品时旧列不会被拿去请求新设备 */
const chosen = ref<{ productKey: string; ids: string[] }>({ productKey: '', ids: [] })

const columns = computed<string[]>({
  get: () => (tableProduct.value && chosen.value.productKey === tableProduct.value ? chosen.value.ids : []),
  set: (ids) => {
    const pk = tableProduct.value
    if (!pk) return
    const next = ids.slice(0, MAX_VALUE_COLUMNS)
    chosen.value = { productKey: pk, ids: next }
    saveColumns(pk, next)
  },
})

const propertyByIdentifier = computed(() => new Map(model.value.map((p) => [p.identifier, p])))

/** 唯一产品变化：取物模型（按产品缓存），再读已存的数值列（丢弃物模型里已没有的） */
watch(tableProduct, async (pk) => {
  modelFailed.value = false
  if (!pk) {
    model.value = []
    return
  }
  try {
    let m = modelCache.get(pk)
    if (!m) {
      m = await thingModelApi.list(pk)
      modelCache.set(pk, m)
    }
    if (tableProduct.value !== pk) return
    model.value = m
    chosen.value = { productKey: pk, ids: loadColumns(pk, m.map((p) => p.identifier)) }
  } catch {
    if (tableProduct.value !== pk) return
    model.value = []
    modelFailed.value = true
  }
})

/** 当前页各设备的最新值：deviceKey → 标识 → 值 */
const values = ref(new Map<string, Map<string, LatestBatchValue>>())
const valuesFailed = ref(false)
const valueSeq = createRequestSeq()

/** 读当前页设备的已选数值列（一次请求，每页最多 100 台，不超过接口的 200 项）；没有列或没有设备时不请求 */
async function refreshValues(): Promise<void> {
  const ids = columns.value
  const devices = items.value
  const id = valueSeq.next()
  if (!ids.length || !devices.length) {
    values.value = new Map()
    valuesFailed.value = false
    return
  }
  try {
    const res = await telemetryApi.latestBatch(devices.map((d) => ({ deviceKey: d.deviceKey, properties: [...ids] })))
    if (!valueSeq.isLatest(id)) return
    values.value = new Map(res.items.map((d) => [d.deviceKey, new Map(d.values.map((v) => [v.identifier, v]))]))
    valuesFailed.value = false
  } catch {
    if (!valueSeq.isLatest(id)) return
    values.value = new Map()
    valuesFailed.value = true
  }
}

// 当前页设备或数值列变化时重新取值（同一组设备与列不重复请求）
watch(
  () => `${items.value.map((d) => d.deviceKey).join(',')}|${columns.value.join(',')}`,
  () => void refreshValues(),
)

/**
 * 数值单元格文字：null / 未上报 / 查不到的设备为「—」（缺测不补零）；枚举有定义显示文字；数值按小数位；有单位追加单位。
 */
function cellText(deviceKey: string, identifier: string): string {
  const v = values.value.get(deviceKey)?.get(identifier)
  if (!v || v.value === null || v.value === undefined) return '—'
  if (v.enumLabel) return v.enumLabel
  const s = typeof v.value === 'number' && v.decimals !== null && v.decimals !== undefined ? v.value.toFixed(v.decimals) : formatValue(v.value)
  return v.unit ? `${s} ${v.unit}` : s
}

/** 数值列表头：「名称（单位）」 */
function columnLabel(identifier: string): string {
  const p = propertyByIdentifier.value.get(identifier)
  if (!p) return identifier
  return p.unit ? `${p.name}（${p.unit}）` : p.name
}

/** 「站点 / 资产」列：站点名 / 资产名，不挂资产只显示站点 */
function orgText(row: DeviceView): string {
  const site = row.siteName ?? row.siteCode
  if (!site) return '—'
  const asset = row.assetName ?? row.assetCode
  return asset ? `${site} / ${asset}` : site
}

defineExpose({ reload, refreshValues, search, productKey })
</script>

<template>
  <div class="node-devices">
    <FilterBar @search="search" @reset="reset">
      <el-form-item label="产品">
        <el-select v-model="productKey" clearable placeholder="全部" class="product-select" data-test="table-product">
          <el-option v-for="p in products" :key="p.productKey" :label="p.name" :value="p.productKey" />
        </el-select>
      </el-form-item>
      <el-form-item label="关键字">
        <el-input v-model="keyword" class="keyword" placeholder="名称或设备 Key" clearable />
      </el-form-item>
    </FilterBar>

    <div class="node-devices__toolbar">
      <div class="node-devices__columns">
        <template v-if="tableProduct">
          <span class="cd-muted">数值列</span>
          <el-select
            v-model="columns"
            data-test="value-columns"
            multiple
            :multiple-limit="MAX_VALUE_COLUMNS"
            collapse-tags
            collapse-tags-tooltip
            clearable
            :placeholder="`选择最多 ${MAX_VALUE_COLUMNS} 个属性`"
            class="columns-select"
          >
            <el-option v-for="p in model" :key="p.identifier" :label="`${p.name}（${p.identifier}）`" :value="p.identifier" />
          </el-select>
          <span v-if="modelFailed" class="node-devices__failed">物模型加载失败</span>
          <span v-else-if="valuesFailed" class="node-devices__failed">最新值加载失败，稍后自动重试</span>
        </template>
        <span v-else-if="multipleProducts" data-test="value-columns-hint" class="cd-muted">表格中有多个产品，按产品筛选后可添加数值列</span>
      </div>
      <el-button v-if="canManage" data-test="assign" type="primary" :disabled="selected.length === 0" @click="emit('assign', selected)">
        调整归属<template v-if="selected.length">（{{ selected.length }}）</template>
      </el-button>
    </div>

    <el-skeleton v-if="!loaded" :rows="5" animated />
    <template v-else>
      <el-table v-loading="loading" :data="items" row-key="deviceKey" @selection-change="onSelectionChange">
        <el-table-column v-if="canManage" type="selection" width="44" />
        <el-table-column label="名称" min-width="180">
          <template #default="{ row }">
            <router-link :to="{ name: 'device-detail', params: { deviceKey: row.deviceKey } }">{{ row.name }}</router-link>
          </template>
        </el-table-column>
        <el-table-column label="Key" prop="deviceKey" min-width="140" />
        <el-table-column label="产品" min-width="130">
          <template #default="{ row }">{{ productNames.get(row.productKey) ?? row.productKey }}</template>
        </el-table-column>
        <el-table-column label="在线" width="80">
          <template #default="{ row }"><OnlineDot :online="row.online" /></template>
        </el-table-column>
        <el-table-column label="最后上报" width="110">
          <template #default="{ row }"><RelativeTime :value="row.lastReportAt" /></template>
        </el-table-column>
        <el-table-column label="站点 / 资产" min-width="160">
          <template #default="{ row }">{{ orgText(row) }}</template>
        </el-table-column>
        <el-table-column v-for="id in columns" :key="id" :label="columnLabel(id)" min-width="120" align="right">
          <template #default="{ row }"><span data-test="value-cell">{{ cellText(row.deviceKey, id) }}</span></template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="failed" description="加载失败，点击重试">
            <el-button type="primary" @click="load">重试</el-button>
          </el-empty>
          <el-empty v-else-if="filtered" description="没有符合条件的设备">
            <el-button @click="reset">重置筛选</el-button>
          </el-empty>
          <el-empty v-else description="该节点下还没有设备">
            <router-link :to="{ name: 'devices' }"><el-button type="primary">去设备列表</el-button></router-link>
          </el-empty>
        </template>
      </el-table>

      <el-pagination
        v-model:current-page="page"
        v-model:page-size="size"
        class="cd-pager"
        layout="total, sizes, prev, pager, next"
        :page-sizes="PAGE_SIZES"
        :total="total"
        @current-change="onPageChange"
        @size-change="onSizeChange"
      />
    </template>
  </div>
</template>

<style scoped>
.node-devices__toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-2);
  margin-bottom: var(--cd-space-3);
}

.node-devices__columns {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-2);
  min-height: 32px;
}

.node-devices__failed {
  color: var(--el-color-danger);
  font-size: var(--el-font-size-small);
}

.product-select {
  width: 180px;
}

.keyword {
  width: 180px;
}

.columns-select {
  width: 320px;
}
</style>
