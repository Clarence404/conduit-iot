<script setup lang="ts">
/**
 * 产品详情页：页头显示产品名称、产品 Key（可复制）与设备数（在线/总数），产品名称同时写入面包屑与浏览器标题；
 * 下方用 ?tab= 区分五个标签（router.replace 切换，不产生历史记录）：
 * - 基本信息：编辑名称、描述、解码器；
 * - 物模型：内分「属性」「服务」两个子标签，子标签与 ?model= 同步（默认属性，不写入地址栏）；
 *   属性的增删改、整体导入导出，属性一次取回，前端分页（useTable，默认每页 10 条，删除后页码自动修正）；
 *   服务由 ServiceListPanel 列出与编辑，只在服务子标签激活时挂载；
 * - 设备：该产品下的设备，服务端分页（useTable），每次切到该标签都重新加载以保持在线状态最新；
 * - 固件（V0.4-C）：FirmwarePackagesPanel 列出、上传、删除固件包，只在该标签激活时挂载。
 * - 规则（V0.5-B）：ProductRulesPanel 列出并管理该产品的告警规则，需 alarm.read，只在该标签激活时挂载。
 * 写操作（保存基本信息、新增/编辑/删除/导入属性、新增/编辑/删除服务、去新建设备、上传/删除固件包）只对可写身份（product.manage）显示，导出对所有人可用。
 */

import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { DocumentCopy } from '@element-plus/icons-vue'
import { productApi } from '@/api/products'
import { deviceApi } from '@/api/devices'
import { codecApi } from '@/api/codecs'
import { thingModelApi } from '@/api/thingModel'
import { problemMessage } from '@/api/errors'
import type { AccessProtocol, CodecView, DeviceView, ProductView, PropertyView } from '@/api/types'
import { codecDisplayName } from '@/utils/thingModel'
import { dataTypeLabel, formatRange } from '@/utils/thingModel'
import { formatCount, formatDateTime } from '@/utils/format'
import { nodeTypeLabel } from '@/utils/gateway'
import { isCollected, isConnectionless, protocolLabel } from '@/utils/protocol'
import { copyText } from '@/utils/clipboard'
import { PAGE_SIZES, pageSlice } from '@/utils/pagination'
import { t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import { modelTabFromQuery, modelTabQuery, tabFromQuery, tabQuery, type ModelTab, type ProductTab } from '@/utils/productTabs'
import { downloadJson } from '@/utils/download'
import { useTable } from '@/composables/useTable'
import { useBreadcrumb } from '@/composables/useBreadcrumb'
import { usePermission } from '@/composables/usePermission'
import { useAuthStore } from '@/stores/auth'
import { canManageBatch } from '@/utils/permissions'
import PageHeader from '@/components/PageHeader.vue'
import OnlineDot from '@/components/OnlineDot.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import PropertyDialog from '@/components/PropertyDialog.vue'
import ThingModelImportDialog from '@/components/ThingModelImportDialog.vue'
import ServiceListPanel from '@/components/ServiceListPanel.vue'
import FirmwarePackagesPanel from '@/components/FirmwarePackagesPanel.vue'
import PointsTab from '@/components/collector/PointsTab.vue'
import ProtocolPicker from '@/components/product/ProtocolPicker.vue'
import ProductRulesPanel from '@/components/product/ProductRulesPanel.vue'

const props = defineProps<{ productKey: string }>()

const route = useRoute()
const router = useRouter()
const { setName } = useBreadcrumb()
const { can, canReadAlarm } = usePermission()
const canWrite = computed(() => can('product.manage', true))
const auth = useAuthStore()
const canBatch = computed(() => canManageBatch(auth.user))

/** 新建批量任务：带上本产品，范围在向导里选 */
function openBatchCreate() {
  void router.push({ name: 'batch-job-create', query: { productKey: props.productKey } })
}

// 当前标签与 ?tab= 同步；用 replace 切换，不产生历史记录
const activeTab = computed<ProductTab>({
  // 没有告警查看权限时 ?tab=rules 回到默认标签（该标签页不渲染，否则没有激活项）
  get: () => {
    const tab = tabFromQuery(route.query.tab)
    // 只有经现场采集程序的产品有「采集点表」
    if (tab === 'points' && product.value && !isCollected(product.value.protocol)) return 'basic'
    return tab === 'rules' && !canReadAlarm.value ? 'basic' : tab
  },
  set: (tab) => {
    void router.replace({ query: tabQuery(route.query, tab) })
  },
})
// 物模型子标签与 ?model= 同步，同样用 replace
const modelTab = computed<ModelTab>({
  get: () => modelTabFromQuery(route.query.model),
  set: (tab) => {
    void router.replace({ query: modelTabQuery(route.query, tab) })
  },
})

const product = ref<ProductView | null>(null)
const codecs = ref<CodecView[]>([])
const properties = ref<PropertyView[]>([])
const fetchingProperties = ref(false)
// 属性加载失败：属性表空态显示「加载失败，点击重试」而不是引导新增
const propertiesFailed = ref(false)
const basic = reactive({ name: '', description: '', codec: '', protocol: 'MQTT' as AccessProtocol, offlineMinutes: 10 })
const savingBasic = ref(false)
const dialogVisible = ref(false)
const editing = ref<PropertyView | null>(null)
const importVisible = ref(false)

// 属性：一次取回全部，前端分页
const {
  items: pagedProperties,
  total: propertyTotal,
  page: propertyPage,
  size: propertySize,
  load: loadPropertyPage,
  onSizeChange: onPropertySizeChange,
  onPageChange: onPropertyPageChange,
} = useTable<PropertyView>((page, size) =>
  Promise.resolve({ items: pageSlice(properties.value, page, size), total: properties.value.length, page, size }),
)

// 设备：服务端分页
const {
  items: devices,
  total: deviceTotal,
  page: devicePage,
  size: deviceSize,
  loading: loadingDevices,
  failed: devicesFailed,
  load: loadDevices,
  onSizeChange: onDeviceSizeChange,
  onPageChange: onDevicePageChange,
} = useTable<DeviceView>((page, size) => deviceApi.list({ productKey: props.productKey, page, size }))

/** 页头里的设备计数文案，如「设备 5（在线 4）」；在线数未知时显示「—」 */
const deviceSummary = computed(() =>
  product.value
    ? t('product.detail.deviceSummary', { total: product.value.deviceCount, online: formatCount(product.value.onlineCount) }, product.value.deviceCount)
    : '',
)

/** 加载产品并回填基本信息表单（会覆盖表单里未保存的修改，只在进入页面时调用）；产品名称写入面包屑。 */
async function loadProduct() {
  try {
    product.value = await productApi.get(props.productKey)
    basic.name = product.value.name
    basic.description = product.value.description ?? ''
    basic.codec = product.value.codec
    basic.protocol = product.value.protocol ?? 'MQTT'
    basic.offlineMinutes = product.value.httpOfflineMinutes ?? 10
    setName(product.value.name)
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/** 属性变化后只刷新属性数与设备计数，不重置基本信息表单里尚未保存的修改 */
async function refreshCounts() {
  try {
    const fresh = await productApi.get(props.productKey)
    if (product.value) {
      product.value = {
        ...product.value,
        propertyCount: fresh.propertyCount,
        deviceCount: fresh.deviceCount,
        onlineCount: fresh.onlineCount,
      }
    }
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/** 复制产品 Key 到剪贴板并提示结果。 */
async function copyProductKey() {
  if (await copyText(props.productKey)) {
    ElMessage.success(t('common.copied'))
  } else {
    ElMessage.warning(t('common.copyFailed'))
  }
}

/** 加载解码器列表，用于基本信息的下拉选项。 */
async function loadCodecs() {
  try {
    codecs.value = await codecApi.list()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/** 加载产品的全部属性（失败时置 propertiesFailed，表格空态改为「加载失败，点击重试」），再按当前页码切片（属性变少导致当前页不存在时 useTable 退到最后一页）。 */
async function loadProperties() {
  fetchingProperties.value = true
  propertiesFailed.value = false
  try {
    properties.value = await thingModelApi.list(props.productKey)
    await loadPropertyPage()
  } catch (e) {
    propertiesFailed.value = true
    ElMessage.error(problemMessage(e))
  } finally {
    fetchingProperties.value = false
  }
}

/** 保存基本信息（名称必填，解码器一并提交）。成功后用服务端返回值更新产品与面包屑；保存中忽略重复点击。 */
async function saveBasic() {
  if (savingBasic.value) return
  if (!basic.name.trim()) {
    ElMessage.warning(t('product.list.nameRequired'))
    return
  }
  savingBasic.value = true
  try {
    product.value = await productApi.update(props.productKey, {
      name: basic.name.trim(),
      description: basic.description.trim() || null,
      codec: basic.codec,
      protocol: basic.protocol,
      httpOfflineMinutes: basic.offlineMinutes ?? 10,
    })
    setName(product.value.name)
    ElMessage.success(t('common.saved'))
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    savingBasic.value = false
  }
}

/** 打开属性对话框，新增模式。 */
function openCreate() {
  editing.value = null
  dialogVisible.value = true
}

/** 打开属性对话框，编辑模式。 */
function openEdit(row: PropertyView) {
  editing.value = row
  dialogVisible.value = true
}

/** 删除属性：先确认再请求（历史数据不会删除），成功后刷新属性列表与计数。 */
async function remove(row: PropertyView) {
  try {
    await confirmAction(
      t('product.property.deleteConfirm', { name: row.name, identifier: row.identifier }),
      t('product.property.deleteTitle'),
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await thingModelApi.remove(props.productKey, row.identifier)
    ElMessage.success(t('common.deleted'))
    await onPropertiesChanged()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/** 导出物模型并下载为 {productKey}.thing-model.json。 */
async function exportModel() {
  try {
    downloadJson(`${props.productKey}.thing-model.json`, await thingModelApi.exportModel(props.productKey))
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/** 属性新增、编辑、删除、导入后统一刷新：并行重载属性列表和产品计数。 */
async function onPropertiesChanged() {
  await Promise.all([loadProperties(), refreshCounts()])
}

// 每次切到「设备」标签都重新拉取，在线状态保持最新
watch(
  activeTab,
  (tab) => {
    if (tab === 'devices') {
      void loadDevices()
    }
  },
  { immediate: true },
)

onMounted(() => {
  void loadProduct()
  void loadCodecs()
  void loadProperties()
})
</script>

<template>
  <div>
    <PageHeader :title="product?.name ?? productKey">
      <template #subtitle>
        {{ $t('product.detail.keyLabel') }}<code>{{ productKey }}</code>
        <el-button link type="primary" :icon="DocumentCopy" @click="copyProductKey">{{ $t('common.copy') }}</el-button>
        <span v-if="product" class="summary"> · {{ protocolLabel(product.protocol) }} · {{ deviceSummary }}</span>
        <el-tag v-if="product" data-test="node-type" class="node-type" :type="product.nodeType === 'GATEWAY' ? 'warning' : 'info'" size="small" disable-transitions>{{ nodeTypeLabel(product.nodeType) }}</el-tag>
      </template>
      <template v-if="canBatch" #actions>
        <el-button data-test="batch-create" @click="openBatchCreate">{{ $t('product.detail.newBatchJob') }}</el-button>
      </template>
    </PageHeader>

    <div class="cd-panel">
      <el-tabs v-model="activeTab">
        <el-tab-pane :label="$t('product.detail.tabBasic')" name="basic">
          <el-form label-width="96px" class="basic" :disabled="!canWrite" @submit.prevent="saveBasic">
            <el-form-item :label="$t('common.name')" required>
              <el-input v-model="basic.name" maxlength="128" />
            </el-form-item>
            <el-form-item :label="$t('common.description')">
              <el-input v-model="basic.description" type="textarea" maxlength="512" />
            </el-form-item>
            <el-form-item :label="$t('product.list.nodeType')">
              <span data-test="node-type-text">{{ nodeTypeLabel(product?.nodeType) }}</span>
              <span class="cd-muted node-hint">{{ $t('product.detail.nodeTypeHint') }}</span>
            </el-form-item>
            <el-form-item :label="$t('product.protocol.label')">
              <ProtocolPicker v-model="basic.protocol" :gateway="product?.nodeType === 'GATEWAY'" :disabled="!canWrite" />
              <div v-if="product?.nodeType !== 'GATEWAY'" class="cd-muted hint">{{ $t('product.protocol.hint') }}</div>
            </el-form-item>
            <el-form-item v-if="product?.nodeType !== 'GATEWAY' && isConnectionless(basic.protocol)" :label="$t('product.list.httpOffline')">
              <el-input-number v-model="basic.offlineMinutes" data-test="offline-minutes" :min="1" :max="1440" :precision="0" />
              <span class="cd-muted node-hint">{{ $t('product.list.minutes') }}</span>
              <div class="cd-muted hint">{{ $t('product.list.httpOfflineHint') }}</div>
            </el-form-item>
            <el-form-item :label="$t('product.list.codec')">
              <el-select v-model="basic.codec">
                <el-option v-for="c in codecs" :key="c.name" :label="codecDisplayName(c.name, c.displayName)" :value="c.name" />
              </el-select>
            </el-form-item>
            <el-form-item v-if="canWrite">
              <el-button type="primary" :loading="savingBasic" @click="saveBasic">{{ $t('common.save') }}</el-button>
            </el-form-item>
          </el-form>
        </el-tab-pane>

        <el-tab-pane :label="$t('product.detail.tabModel')" name="model">
          <el-tabs v-model="modelTab" class="model-tabs">
            <el-tab-pane :label="$t('product.property.tab')" name="properties">
              <div class="toolbar">
                <span class="cd-muted">{{ $t('product.property.count', { count: properties.length }, properties.length) }}</span>
                <div>
                  <el-button v-if="canWrite" @click="importVisible = true">{{ $t('product.property.import') }}</el-button>
                  <el-button @click="exportModel">{{ $t('product.property.export') }}</el-button>
                  <el-button v-if="canWrite" type="primary" @click="openCreate">{{ $t('product.property.add') }}</el-button>
                </div>
              </div>
              <el-table v-loading="fetchingProperties" :data="pagedProperties">
                <el-table-column prop="identifier" :label="$t('product.property.identifier')" width="160" />
                <el-table-column prop="name" :label="$t('common.name')" min-width="140" />
                <el-table-column :label="$t('product.property.dataTypeColumn')" width="100">
                  <template #default="{ row }">
                    <el-tooltip v-if="row.expression" :content="row.expression" placement="top">
                      <el-tag size="small" disable-transitions data-test="computed-tag">{{ $t('product.formula.tag') }}</el-tag>
                    </el-tooltip>
                    <template v-else>{{ dataTypeLabel(row.dataType) }}</template>
                  </template>
                </el-table-column>
                <el-table-column :label="$t('product.property.unit')" width="90">
                  <template #default="{ row }">{{ row.unit ?? '—' }}</template>
                </el-table-column>
                <el-table-column :label="$t('product.property.range')" width="160">
                  <template #default="{ row }">{{ formatRange(row.minValue, row.maxValue) }}</template>
                </el-table-column>
                <el-table-column :label="$t('product.property.decimals')" width="100">
                  <template #default="{ row }">{{ row.decimals ?? '—' }}</template>
                </el-table-column>
                <el-table-column :label="$t('product.property.writable')" width="100">
                  <template #default="{ row }">
                    <el-tag v-if="row.writable" type="success" size="small" disable-transitions>{{ $t('product.property.writable') }}</el-tag>
                    <span v-else class="cd-muted">—</span>
                  </template>
                </el-table-column>
                <el-table-column v-if="canWrite" :label="$t('common.actions')" width="140" fixed="right">
                  <template #default="{ row }">
                    <el-button link type="primary" @click="openEdit(row)">{{ $t('common.edit') }}</el-button>
                    <el-button link type="danger" @click="remove(row)">{{ $t('common.delete') }}</el-button>
                  </template>
                </el-table-column>
                <template #empty>
                  <el-empty v-if="propertiesFailed" :description="$t('common.loadFailed')">
                    <el-button type="primary" @click="loadProperties">{{ $t('common.retry') }}</el-button>
                  </el-empty>
                  <el-empty v-else :description="canWrite ? $t('product.property.emptyWritable') : $t('product.property.empty')">
                    <el-button v-if="canWrite" type="primary" @click="openCreate">{{ $t('product.property.add') }}</el-button>
                    <el-button v-if="canWrite" @click="importVisible = true">{{ $t('product.property.importModel') }}</el-button>
                  </el-empty>
                </template>
              </el-table>
              <el-pagination
                v-model:current-page="propertyPage"
                v-model:page-size="propertySize"
                class="cd-pager"
                layout="total, sizes, prev, pager, next"
                :page-sizes="PAGE_SIZES"
                :total="propertyTotal"
                @current-change="onPropertyPageChange"
                @size-change="onPropertySizeChange"
              />
            </el-tab-pane>
            <el-tab-pane :label="$t('product.service.tab')" name="services">
              <ServiceListPanel v-if="modelTab === 'services'" :product-key="productKey" :can-write="canWrite" />
            </el-tab-pane>
          </el-tabs>
        </el-tab-pane>

        <el-tab-pane v-if="isCollected(product?.protocol)" :label="$t('product.detail.tabPoints')" name="points">
          <PointsTab v-if="activeTab === 'points' && product" :protocol="product.protocol" :product-key="productKey" :properties="properties" :can-write="canWrite" />
        </el-tab-pane>

        <el-tab-pane :label="$t('product.detail.tabDevices')" name="devices">
          <el-table v-loading="loadingDevices" :data="devices">
            <el-table-column :label="$t('common.name')" min-width="180">
              <template #default="{ row }">
                <router-link :to="{ name: 'device-detail', params: { deviceKey: row.deviceKey } }">{{ row.name }}</router-link>
              </template>
            </el-table-column>
            <el-table-column prop="deviceKey" :label="$t('product.detail.deviceKey')" width="190" />
            <el-table-column :label="$t('product.detail.online')" width="90">
              <template #default="{ row }"><OnlineDot :online="row.online" /></template>
            </el-table-column>
            <el-table-column :label="$t('product.detail.status')" width="90">
              <template #default="{ row }">
                <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'" size="small">
                  {{ $t(row.status === 'ENABLED' ? 'product.enums.deviceStatus.ENABLED' : 'product.enums.deviceStatus.DISABLED') }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column :label="$t('product.detail.lastReport')" width="120">
              <template #default="{ row }"><RelativeTime :value="row.lastReportAt" /></template>
            </el-table-column>
            <el-table-column :label="$t('common.createdAt')" width="180">
              <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
            </el-table-column>
            <template #empty>
              <el-empty v-if="devicesFailed" :description="$t('common.loadFailed')">
                <el-button type="primary" @click="loadDevices">{{ $t('common.retry') }}</el-button>
              </el-empty>
              <el-empty v-else :description="$t('product.detail.noDevices')">
                <el-button v-if="canWrite" type="primary" @click="router.push({ name: 'devices' })">{{ $t('product.detail.goCreateDevice') }}</el-button>
              </el-empty>
            </template>
          </el-table>
          <el-pagination
            v-model:current-page="devicePage"
            v-model:page-size="deviceSize"
            class="cd-pager"
            layout="total, sizes, prev, pager, next"
            :page-sizes="PAGE_SIZES"
            :total="deviceTotal"
            @current-change="onDevicePageChange"
            @size-change="onDeviceSizeChange"
          />
        </el-tab-pane>

        <el-tab-pane :label="$t('product.detail.tabFirmware')" name="firmware">
          <FirmwarePackagesPanel v-if="activeTab === 'firmware'" :product-key="productKey" :can-write="canWrite" />
        </el-tab-pane>

        <el-tab-pane v-if="canReadAlarm" :label="$t('product.detail.tabRules')" name="rules">
          <ProductRulesPanel v-if="activeTab === 'rules'" :product-key="productKey" locked />
        </el-tab-pane>
      </el-tabs>
    </div>

    <PropertyDialog v-model="dialogVisible" :product-key="productKey" :property="editing" :properties="properties" @saved="onPropertiesChanged" />
    <ThingModelImportDialog v-model="importVisible" :product-key="productKey" @imported="onPropertiesChanged" />
  </div>
</template>

<style scoped>
.hint {
  flex-basis: 100%;
  line-height: 1.4;
  margin-top: var(--cd-space-1);
}
.basic {
  max-width: 560px;
}
.node-type {
  margin-left: var(--cd-space-2);
}
.node-hint {
  margin-left: var(--cd-space-2);
}
.toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: var(--cd-space-2);
  align-items: center;
  justify-content: space-between;
  margin-bottom: var(--cd-space-3);
}
</style>
