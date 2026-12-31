<script setup lang="ts">
/**
 * 设备列表页：筛选栏（主行：关键字、产品、在线状态、启用状态；「更多筛选」：最后上报、创建时间；回车即查询）+ 服务端分页（useTable，默认每页 10 条）；在线状态用圆点，启用状态用标签，
 * 「接入方式」列：实际用的协议（V1.1-D，没连过的显示产品选的），第二行写经哪台网关（链接到网关详情）、与产品设置不同或还没连过；筛选栏有同名下拉（protocol / access）。
 * 「站点 / 资产」列（V0.6-A）：「站点名 / 资产名」，不挂资产只显示站点；筛选栏「站点 / 资产」用共享树形选择 OrgTreeSelect（只可选站点或资产），
 * 选站点含其全部资产的设备，选资产含后代资产的设备，同步到 query 的 siteCode / assetCode（至多一个）。
 * 最后上报显示相对时间，「固件版本」列显示设备最近上报的固件版本（V0.4-C，未上报为「—」）。支持新建设备、批量导入（V0.4-B，DeviceImportDialog）、启用/禁用、删除（只读身份看不到这些操作），行内可跳到设备详情与所属产品。
 * 「重置密钥」已移到设备详情的「凭据」标签。已退役设备显示灰色「已退役」标签、不显示启用/禁用（退役不可逆），仍可删除；状态筛选含「已退役」。
 * 创建设备的响应里有密钥明文，通过 SecretDialog 只展示一次。首次加载显示骨架屏，没有设备时引导新建，加载失败时改为「加载失败，点击重试」。
 * 查询只使用「已应用」的筛选条件（点查询/回车时才从输入框复制）：翻页、刷新、新建默认产品、空态判断都以它为准，不受尚未提交的输入影响。
 * 已应用的筛选同步到路由 query（router.replace，键见 utils/deviceFilters），进入页面时从 query 还原（非法值忽略），
 * 因此 /devices?online=true 之类的链接可直接打开筛选结果；「更多筛选」里有条件生效时保持展开，开关上显示个数。
 * V0.6-B「导出 CSV」（有 device.read 的身份可见）：按已应用的筛选导出（不含未提交的输入），列表 total 超过 5 万行时直接提示、不发请求；
 * 导出中按钮显示「导出中…」并禁用，在线状态不可用时提示相关列为空（见 useExport）。
 */

import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Download, Plus, Refresh, Upload } from '@element-plus/icons-vue'
import { deviceApi } from '@/api/devices'
import { productApi } from '@/api/products'
import { siteApi } from '@/api/organization'
import { useAuthStore } from '@/stores/auth'
import { canManageBatch, canRead } from '@/utils/permissions'
import { EXPORT_MAX_ROWS, exportDevices } from '@/api/exports'
import { useExport } from '@/composables/useExport'
import { problemMessage } from '@/api/errors'
import type { AccessProtocol, DeviceStatus, DeviceView, OrgRef, ProductView, SiteView } from '@/api/types'
import { hiddenGatewayText } from '@/utils/gateway'
import { COLLECTED_PROTOCOLS, deviceProtocol, DIRECT_PROTOCOLS, protocolDiffers, protocolLabel } from '@/utils/protocol'
import { t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import { PAGE_SIZES } from '@/utils/pagination'
import {
  dayRangeToMillis,
  DEVICE_STATUS_OPTIONS,
  deviceStatusMeta,
  emptyDeviceFilters,
  hasAnyFilter,
  hiddenFilterCount,
  isCanonicalQuery,
  millisToDayRange,
  parseDeviceQuery,
  sameDeviceFilters,
  toDeviceParams,
  toDeviceQuery,
} from '@/utils/deviceFilters'
import { useTable } from '@/composables/useTable'
import { usePermission } from '@/composables/usePermission'
import PageHeader from '@/components/PageHeader.vue'
import FilterBar from '@/components/FilterBar.vue'
import OnlineDot from '@/components/OnlineDot.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import SecretDialog from '@/components/SecretDialog.vue'
import DeviceImportDialog from '@/components/DeviceImportDialog.vue'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'

const router = useRouter()
const route = useRoute()
const { can } = usePermission()
const auth = useAuthStore()
const canWrite = computed(() => can('device.manage'))
const canBatch = computed(() => canManageBatch(auth.user))
const canExport = computed(() => canRead(auth.user, 'device.read'))
const { exporting, runWithin } = useExport()

/** 导出 CSV：只用已应用的筛选；列表 total 超过上限时直接提示 */
function exportCsv() {
  const params = toDeviceParams(applied)
  void runWithin(total.value, EXPORT_MAX_ROWS, () => exportDevices(params))
}

/** 新建批量任务：只带上当前已应用筛选里的产品（站点 / 资产筛选不带过去，圈选范围在向导里选） */
function openBatchCreate() {
  void router.push({ name: 'batch-job-create', query: applied.productKey ? { productKey: applied.productKey } : {} })
}
function rowCan(row: DeviceView, permission: string) { return row.permissions ? row.permissions.includes(permission) : can(permission) }
const sites = ref<SiteView[]>([])

const products = ref<ProductView[]>([])
const productNames = computed(() => new Map(products.value.map((p) => [p.productKey, p.name])))
// 筛选栏里正在编辑的输入；点「查询」才复制到 applied。进入页面时从路由 query 还原（非法值忽略）
const filters = reactive(parseDeviceQuery(route.query))
/** 「接入方式」一个下拉两类选项：按协议，或按直连 / 经网关 */
const accessChoice = computed<string>({
  get: () => filters.protocol || filters.access,
  set: (v) => {
    const byRoute = v === 'DIRECT' || v === 'GATEWAY'
    filters.access = byRoute ? v : ''
    filters.protocol = byRoute ? '' : (v as AccessProtocol | '')
  },
})
// 最近一次查询所用的筛选条件：翻页、刷新、空态与新建默认产品都读它
const applied = reactive(parseDeviceQuery(route.query))
const filtered = computed(() => hasAnyFilter(applied))
/** 空列表（无筛选）的说明：可写身份给出创建引导，只读身份只显示中性文字 */
const emptyDescription = computed(() => {
  if (!canWrite.value) return t('device.list.empty')
  return products.value.length === 0 ? t('device.list.emptyNoProduct') : t('device.list.emptyNoDevice')
})

// 「更多筛选」：moreOpen 是手动展开标记；已应用的隐藏条件有生效项时强制展开（此时开关禁用）。
// 角标个数与强制展开都只看已应用的条件；编辑隐藏字段不会收起，且会把 moreOpen 置为 true
const moreOpen = ref(hiddenFilterCount(applied) > 0)
const moreCount = computed(() => hiddenFilterCount(applied))
const moreLocked = computed(() => moreCount.value > 0)
const moreExpanded = computed(() => moreOpen.value || moreLocked.value)
watch(
  () => [filters.reported, filters.createdFrom],
  () => {
    moreOpen.value = true
  },
)

/** 「站点 / 资产」树形选择的绑定值：与 filters 的 siteCode / assetCode 互转（只设其一，清空两者都清） */
const scopeRef = computed<OrgRef | null>({
  get: (): OrgRef | null => {
    if (filters.assetCode) return { type: 'ASSET', code: filters.assetCode }
    if (filters.siteCode) return { type: 'SITE', code: filters.siteCode }
    return null
  },
  set: (ref: OrgRef | null) => {
    filters.siteCode = ref?.type === 'SITE' && ref.code ? ref.code : ''
    filters.assetCode = ref?.type === 'ASSET' && ref.code ? ref.code : ''
  },
})

/** 「站点 / 资产」列的文字：站点名 / 资产名；不挂资产只显示站点；没有站点信息显示「—」 */
function orgText(row: DeviceView): string {
  const site = row.siteName ?? row.siteCode
  if (!site) return '—'
  const asset = row.assetName ?? row.assetCode
  return asset ? `${site} / ${asset}` : site
}

/** 创建时间日期选择器的绑定值：与 filters 的毫秒区间互转（结束日含当天，所以 createdTo 取次日 0 点） */
const createdRange = computed<[Date, Date] | null>({
  get: () => (filters.createdFrom !== null && filters.createdTo !== null ? millisToDayRange(filters.createdFrom, filters.createdTo) : null),
  set: (range) => {
    if (range) {
      const { from, to } = dayRangeToMillis(range[0], range[1])
      filters.createdFrom = from
      filters.createdTo = to
    } else {
      filters.createdFrom = null
      filters.createdTo = null
    }
  },
})

const { items, total, page, size, loading, loaded, failed, load, search: searchPage, onSizeChange, onPageChange } = useTable<DeviceView>(
  (p, s) => deviceApi.list({ ...toDeviceParams(applied), page: p, size: s }),
)

const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({ productKey: '', name: '', siteCode: '' })

const importVisible = ref(false)
const secretVisible = ref(false)
const secret = reactive({ deviceKey: '', value: '' })

// 行级操作进行中的设备 Key，防止重复触发
const busy = reactive(new Set<string>())

/** 加载产品列表，供筛选下拉、新建表单和产品名称显示使用（最多取 100 个）。 */
async function loadProducts() {
  try {
    products.value = (await productApi.list(1, 100)).items
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/** 应用输入框里的筛选条件（关键字去首尾空格），同步到路由 query，并回到第 1 页查询。有隐藏条件生效时把展开标记置为 true，重置后行仍保持展开。 */
function search() {
  filters.keyword = filters.keyword.trim()
  Object.assign(applied, filters)
  if (hiddenFilterCount(applied) > 0) {
    moreOpen.value = true
  }
  void router.replace({ query: toDeviceQuery(applied) })
  return searchPage()
}

/** 清空筛选条件（输入、已应用的与路由 query）并回到第 1 页查询。 */
function reset() {
  Object.assign(filters, emptyDeviceFilters())
  void search()
}

/** 打开新建对话框：产品默认取已应用筛选的产品，没有筛选则取第一个产品。 */
function openCreate() {
  createForm.productKey = applied.productKey || products.value[0]?.productKey || ''
  createForm.name = ''
  createForm.siteCode = ''
  if (auth.user?.authorizationEnforced) {
    void siteApi.list().then((v) => { sites.value = v }).catch((e) => ElMessage.error(problemMessage(e)))
  }
  createVisible.value = true
}

/** 创建设备：成功后关闭对话框、展示一次性密钥并刷新列表。创建中忽略重复点击。 */
async function create() {
  if (creating.value) {
    return
  }
  if (!createForm.productKey || !createForm.name.trim()) {
    ElMessage.warning(t('device.list.productAndNameRequired'))
    return
  }
  creating.value = true
  try {
    if (auth.user?.authorizationEnforced && !createForm.siteCode) { ElMessage.warning(t('device.list.siteRequired')); return }
    const res = createForm.siteCode
      ? await deviceApi.create(createForm.productKey, createForm.name.trim(), createForm.siteCode)
      : await deviceApi.create(createForm.productKey, createForm.name.trim())
    createVisible.value = false
    showSecret(res.device.deviceKey, res.deviceSecret)
    await load()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    creating.value = false
  }
}

/** 弹出密钥对话框，展示设备密钥（只此一次）。 */
function showSecret(deviceKey: string, value: string) {
  secret.deviceKey = deviceKey
  secret.value = value
  secretVisible.value = true
}

/**
 * 启用/禁用设备（操作列按钮）：切换为相反状态，成功后用服务端返回的状态回写该行；失败时提示，该行保持不变。
 * 同一设备操作进行中时忽略重复触发。
 */
async function toggleStatus(row: DeviceView) {
  if (busy.has(row.deviceKey)) {
    return
  }
  busy.add(row.deviceKey)
  const next: DeviceStatus = row.status === 'ENABLED' ? 'DISABLED' : 'ENABLED'
  try {
    const updated = await deviceApi.update(row.deviceKey, row.name, next)
    row.status = updated.status
    ElMessage.success(updated.status === 'ENABLED' ? t('device.list.enabled') : t('device.list.disabled'))
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    busy.delete(row.deviceKey)
  }
}

/** 导入成功：刷新列表（对话框保持打开，直到用户确认已保存密钥） */
function onImported() {
  void load()
}

/** 删除设备：先确认再请求；成功后重新加载（删掉当前页最后一条时 useTable 自动退到上一页）。 */
async function remove(row: DeviceView) {
  if (busy.has(row.deviceKey)) {
    return
  }
  busy.add(row.deviceKey)
  try {
    try {
      const tail = row.status === 'RETIRED' ? t('device.list.deleteRetiredTail') : ''
      await confirmAction(t('device.list.deleteConfirm', { name: row.name }) + tail, t('device.list.deleteTitle'), { type: 'warning' })
    } catch {
      return
    }
    try {
      await deviceApi.remove(row.deviceKey)
      ElMessage.success(t('common.deleted'))
      await load()
    } catch (e) {
      ElMessage.error(problemMessage(e))
    }
  } finally {
    busy.delete(row.deviceKey)
  }
}

/** 若当前 URL 的 query 含被忽略的非法值/无关键，改写成规范形式（replace，不产生历史记录） */
function normalizeUrl() {
  if (!isCanonicalQuery(route.query)) {
    void router.replace({ query: toDeviceQuery(parseDeviceQuery(route.query)) })
  }
}

/**
 * 路由 query 在页面不卸载的情况下变化（如已在 /devices?online=true 时点击侧边栏「设备」）：
 * 解析结果与已应用的筛选不同就同步到输入与已应用并回到第 1 页查询。search() 自己写入 query 时解析结果与 applied 相同，
 * 所以不会重复加载，也不会循环；离开本页时（路由已不是设备列表）忽略。
 */
watch(
  () => route.query,
  () => {
    if (route.name !== 'devices') {
      return
    }
    const parsed = parseDeviceQuery(route.query)
    if (!sameDeviceFilters(parsed, applied)) {
      Object.assign(filters, parsed)
      Object.assign(applied, parsed)
      if (hiddenFilterCount(applied) > 0) {
        moreOpen.value = true
      }
      void searchPage()
    }
    normalizeUrl()
  },
)

/** 进入页面：产品列表与设备列表并行加载（产品名称只用于显示，晚到也会更新），并把非法 query 改写干净。 */
onMounted(() => {
  void loadProducts()
  void load()
  normalizeUrl()
})
</script>

<template>
  <div>
    <PageHeader :title="$t('device.list.title')" :subtitle="$t('device.list.subtitle')">
      <template #actions>
        <el-button :icon="Refresh" :loading="loading" @click="load">{{ $t('device.list.refresh') }}</el-button>
        <el-button v-if="canExport" data-test="device-export" :icon="Download" :loading="exporting" :disabled="exporting" @click="exportCsv">
          {{ exporting ? $t('device.list.exporting') : $t('device.list.exportCsv') }}
        </el-button>
        <el-button v-if="canBatch" data-test="batch-create" @click="openBatchCreate">{{ $t('device.list.newBatchJob') }}</el-button>
        <el-button v-if="canWrite" data-test="device-import" :icon="Upload" :disabled="products.length === 0" @click="importVisible = true">{{ $t('device.list.import') }}</el-button>
        <el-button v-if="canWrite" type="primary" :icon="Plus" :disabled="products.length === 0" @click="openCreate">{{ $t('device.list.create') }}</el-button>
      </template>
    </PageHeader>

    <div class="cd-panel">
      <FilterBar :expanded="moreExpanded" :more-count="moreCount" :locked="moreLocked" @search="search" @reset="reset" @toggle="moreOpen = !moreOpen">
        <el-form-item :label="$t('device.list.keyword')">
          <el-input v-model="filters.keyword" class="keyword" :placeholder="$t('device.list.keywordPlaceholder')" clearable />
        </el-form-item>
        <el-form-item :label="$t('device.list.product')">
          <el-select v-model="filters.productKey" clearable :placeholder="$t('common.all')" class="product-select">
            <el-option v-for="p in products" :key="p.productKey" :label="p.name" :value="p.productKey" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('device.list.siteAsset')">
          <OrgTreeSelect v-model="scopeRef" :levels="['SITE', 'ASSET']" :placeholder="$t('common.all')" class="scope-select" />
        </el-form-item>
        <el-form-item :label="$t('device.list.onlineStatus')">
          <el-select v-model="filters.online" class="short-select" data-test="filter-online">
            <el-option :label="$t('common.all')" value="" />
            <el-option :label="$t('presence.online')" value="true" />
            <el-option :label="$t('presence.offline')" value="false" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('device.list.access')">
          <el-select v-model="accessChoice" class="short-select" data-test="filter-access">
            <el-option :label="$t('common.all')" value="" />
            <el-option-group :label="$t('product.protocol.label')">
              <el-option v-for="p in [...DIRECT_PROTOCOLS, ...COLLECTED_PROTOCOLS]" :key="p" :label="protocolLabel(p)" :value="p" />
            </el-option-group>
            <el-option-group :label="$t('device.list.accessRoute')">
              <el-option :label="$t('device.list.accessDirect')" value="DIRECT" />
              <el-option :label="$t('device.list.accessViaGateway')" value="GATEWAY" />
            </el-option-group>
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('device.list.status')">
          <el-select v-model="filters.status" class="short-select" data-test="filter-status">
            <el-option :label="$t('common.all')" value="" />
            <el-option v-for="o in DEVICE_STATUS_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <template #more>
          <el-form-item :label="$t('device.list.lastReport')">
            <el-select v-model="filters.reported" class="reported-select" data-test="filter-reported">
              <el-option :label="$t('common.all')" value="" />
              <el-option :label="$t('device.list.reportedRecent')" value="RECENT" />
              <el-option :label="$t('device.list.reportedStale')" value="STALE" />
              <el-option :label="$t('device.list.reportedNever')" value="NEVER" />
            </el-select>
          </el-form-item>
          <el-form-item :label="$t('device.list.createdTime')">
            <el-date-picker
              v-model="createdRange"
              type="daterange"
              :range-separator="$t('device.list.rangeSeparator')"
              :start-placeholder="$t('device.list.startDate')"
              :end-placeholder="$t('device.list.endDate')"
              class="created-picker"
            />
          </el-form-item>
        </template>
      </FilterBar>

      <el-skeleton v-if="!loaded" :rows="5" animated />
      <template v-else>
        <el-table v-loading="loading" :data="items">
          <el-table-column :label="$t('common.name')" min-width="200">
            <template #default="{ row }">
              <router-link :to="{ name: 'device-detail', params: { deviceKey: row.deviceKey } }">{{ row.name }}</router-link>
              <div class="cd-muted">{{ row.deviceKey }}</div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('device.list.product')" min-width="160">
            <template #default="{ row }">
              <router-link :to="{ name: 'product-detail', params: { productKey: row.productKey } }">
                {{ productNames.get(row.productKey) ?? row.productKey }}
              </router-link>
            </template>
          </el-table-column>
          <el-table-column :label="$t('device.list.siteAsset')" min-width="180">
            <template #default="{ row }"><span data-test="org-cell">{{ orgText(row) }}</span></template>
          </el-table-column>
          <el-table-column :label="$t('device.list.online')" width="90">
            <template #default="{ row }"><OnlineDot :online="row.online" /></template>
          </el-table-column>
          <el-table-column :label="$t('device.list.access')" width="150">
            <template #default="{ row }">
              <div data-test="access-cell">
                {{ protocolLabel(deviceProtocol(row)) }}
                <div v-if="row.gatewayKey" class="cd-muted">
                  {{ $t('device.list.accessViaGateway') }}
                  <router-link :to="{ name: 'device-detail', params: { deviceKey: row.gatewayKey } }">{{ row.gatewayName ?? row.gatewayKey }}</router-link>
                </div>
                <div v-else-if="row.hasGateway" class="cd-muted">{{ hiddenGatewayText() }}</div>
                <div v-else-if="protocolDiffers(row)" class="differs">{{ $t('device.list.protocolDiffers', { protocol: protocolLabel(row.productProtocol) }) }}</div>
                <div v-else-if="row.protocol === null" class="cd-muted">{{ $t('device.list.neverConnected') }}</div>
              </div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('device.list.status')" width="90">
            <template #default="{ row }">
              <el-tag :type="deviceStatusMeta(row.status).tagType" :effect="deviceStatusMeta(row.status).effect" size="small">
                {{ deviceStatusMeta(row.status).label }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column :label="$t('device.list.lastReport')" width="120">
            <template #default="{ row }"><RelativeTime :value="row.lastReportAt" /></template>
          </el-table-column>
          <el-table-column :label="$t('device.list.firmwareVersion')" width="150">
            <template #default="{ row }"><span data-test="firmware-cell">{{ row.firmwareVersion ?? '—' }}</span></template>
          </el-table-column>
          <el-table-column :label="$t('common.actions')" width="180" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" @click="router.push({ name: 'device-detail', params: { deviceKey: row.deviceKey } })">
                {{ $t('device.list.detail') }}
              </el-button>
              <template v-if="rowCan(row, 'device.manage')">
                <el-button v-if="row.status !== 'RETIRED'" link :type="row.status === 'ENABLED' ? 'warning' : 'success'" :loading="busy.has(row.deviceKey)" @click="toggleStatus(row)">
                  {{ row.status === 'ENABLED' ? $t('device.list.disable') : $t('device.list.enable') }}
                </el-button>
                <el-button link type="danger" @click="remove(row)">{{ $t('common.delete') }}</el-button>
              </template>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="failed" :description="$t('common.loadFailed')">
              <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
            </el-empty>
            <el-empty v-else-if="filtered" :description="$t('device.list.noMatch')">
              <el-button @click="reset">{{ $t('device.list.resetFilters') }}</el-button>
            </el-empty>
            <el-empty v-else :description="emptyDescription">
              <template v-if="canWrite">
                <el-button v-if="products.length === 0" type="primary" @click="router.push({ name: 'products' })">{{ $t('device.list.goCreateProduct') }}</el-button>
                <el-button v-else type="primary" @click="openCreate">{{ $t('device.list.create') }}</el-button>
              </template>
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

    <el-dialog v-model="createVisible" :title="$t('device.list.create')" width="min(480px, 92vw)" :close-on-click-modal="false">
      <el-form label-width="90px" @submit.prevent="create">
        <el-form-item :label="$t('device.list.product')" required>
          <el-select v-model="createForm.productKey" style="width: 100%">
            <el-option v-for="p in products" :key="p.productKey" :label="p.name" :value="p.productKey" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('common.name')" required>
          <el-input v-model="createForm.name" maxlength="128" />
        </el-form-item>
        <el-form-item v-if="auth.user?.authorizationEnforced" :label="$t('device.list.site')" required>
          <el-select v-model="createForm.siteCode" :placeholder="$t('device.list.sitePlaceholder')">
            <el-option v-for="s in sites.filter((s) => s.permissions?.includes('device.manage'))" :key="s.code" :value="s.code" :label="s.name" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">{{ $t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="creating" @click="create">{{ $t('device.list.submitCreate') }}</el-button>
      </template>
    </el-dialog>

    <SecretDialog v-model="secretVisible" :device-key="secret.deviceKey" :secret="secret.value" />
    <DeviceImportDialog
      v-if="canWrite"
      v-model="importVisible"
      :products="products"
      :default-product-key="applied.productKey"
      @imported="onImported"
    />
  </div>
</template>

<style scoped>
.differs {
  font-size: 12px;
  color: var(--el-color-warning-dark-2);
}
.product-select {
  width: 180px;
}
.scope-select {
  width: 220px;
}
.short-select {
  width: 110px;
}
.reported-select {
  width: 180px;
}
.created-picker {
  width: 260px;
}
</style>
