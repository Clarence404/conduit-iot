<script setup lang="ts">
/**
 * 设备详情页：上方设备信息卡（名称、在线与启用状态、所属产品、设备 Key、最后上报、创建日期，「连接参数」弹窗与「编辑」，「编辑」只对可写身份显示）；
 * 下方「最新值 | 历史 | 控制 | 影子 | 凭据 | 固件 | 告警」七个标签页（网关设备，即所属产品为网关类型，另有「子设备」，V0.4-D），标签与 ?tab= 同步（router.replace，不产生历史记录）。
 * 「凭据」（V0.4-B）由 CredentialPanel 展示密钥生效时间、在线轮换与重置密钥，能否操作取行权限 device.secret.rotate。
 * 「固件」（V0.4-C）由 DeviceFirmwarePanel 展示当前固件版本、进行中的升级与升级记录，能否升级 / 取消取行权限 device.command。
 * 「告警」（V0.5-B）由 DeviceAlarmsPanel 展示该设备的告警记录，需要 alarm.read（没有时标签隐藏）。
 * 信息卡右侧「更多 → 退役」（device.manage）打开 RetireDeviceDialog；已退役设备顶部常驻提示条，编辑、调整归属、下发、影子、凭据与固件写操作和「更多」全部隐藏。
 * 「子设备」（?tab=subdevices）由 SubDevicesPanel 列出绑定的子设备并绑定 / 解绑（device.manage）；非网关设备没有该标签，地址栏带该标签时回到「最新值」。
 * 最新值每 5 秒轮询，交给 LatestValuesPanel 以卡片或表格展示；点击卡片切到历史标签并只选中该测点（?tab=history&props=Ua）。
 * HistoryPanel 只在历史标签激活时挂载，从 ?props= 读取初始选中；有设备行权限 telemetry.history.read 时其工具栏有「导出」（V0.6-B）。CommandPanel（下发指令与指令记录）只在控制标签激活时挂载，
 * 离开标签即卸载，其轮询随之停止；能否下发取设备行权限 device.command，没有行权限时回退到 usePermission().can('device.command')。设备名称写入面包屑与浏览器标题；
 * 物模型用于判断卡片是数值还是状态量，取不到时按值本身判断。
 * 路由从一台设备切到另一台时组件会被复用：deviceKey 变化时先清掉面包屑里的旧名称与页面状态再加载新设备，旧设备的迟到响应被丢弃。
 */

import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { deviceApi } from '@/api/devices'
import { assetApi, siteApi } from '@/api/organization'
import { productApi } from '@/api/products'
import { thingModelApi } from '@/api/thingModel'
import { problemMessage } from '@/api/errors'
import type { AssetView, DeviceAssignmentView, DeviceView, PointView, PropertyView, SiteView } from '@/api/types'
import { deviceTabFromQuery, deviceTabQuery, historyQuery, propsFromQuery, type DeviceTab } from '@/utils/deviceTabs'
import { createRequestSeq } from '@/utils/requestSeq'
import { usePolling } from '@/composables/usePolling'
import { useBreadcrumb } from '@/composables/useBreadcrumb'
import { usePermission } from '@/composables/usePermission'
import { useAuthStore } from '@/stores/auth'
import { canRead } from '@/utils/permissions'
import DeviceInfoCard from '@/components/DeviceInfoCard.vue'
import ConnectionDialog from '@/components/ConnectionDialog.vue'
import LatestValuesPanel from '@/components/LatestValuesPanel.vue'
import HistoryPanel from '@/components/HistoryPanel.vue'
import CommandPanel from '@/components/CommandPanel.vue'
import ShadowPanel from '@/components/ShadowPanel.vue'
import CredentialPanel from '@/components/CredentialPanel.vue'
import DeviceFirmwarePanel from '@/components/DeviceFirmwarePanel.vue'
import CollectorPanel from '@/components/collector/CollectorPanel.vue'
import SubDevicesPanel from '@/components/device/SubDevicesPanel.vue'
import DeviceAlarmsPanel from '@/components/device/DeviceAlarmsPanel.vue'
import RetireDeviceDialog from '@/components/RetireDeviceDialog.vue'
import { ArrowDown } from '@element-plus/icons-vue'
import { t } from '@/i18n'

// 不能叫 key：key 是 Vue 保留属性，不会作为 prop 传入
const props = defineProps<{ deviceKey: string }>()

const route = useRoute()
const router = useRouter()
const { setName } = useBreadcrumb()
const { canWrite: legacyCanWrite, can, canReadAlarm } = usePermission()
const auth = useAuthStore()
/** 已退役：只能查看与删除，所有写操作隐藏 */
const retired = computed(() => device.value?.status === 'RETIRED')
const canManage = computed(() => device.value?.permissions ? device.value.permissions.includes('device.manage') : legacyCanWrite.value)
const canWrite = computed(() => canManage.value && !retired.value)
const canCommand = computed(() =>
  !retired.value && (device.value?.permissions ? device.value.permissions.includes('device.command') : can('device.command')),
)
const canRotate = computed(() =>
  !retired.value && (device.value?.permissions ? device.value.permissions.includes('device.secret.rotate') : can('device.secret.rotate')),
)
/** 能否导出历史（V0.6-B）：设备行权限 telemetry.history.read，没有行权限时按身份判断（退役设备也可导出历史） */
const canExportHistory = computed(() =>
  device.value?.permissions ? device.value.permissions.includes('telemetry.history.read') : canRead(auth.user, 'telemetry.history.read'),
)
const retireVisible = ref(false)

// 当前标签与 ?tab= 同步；用 replace 切换，不产生历史记录
const activeTab = computed<DeviceTab>({
  // 非网关设备没有「子设备」标签；产品信息取回之前保持原值，避免先闪一下别的标签。
  // 没有告警查看权限时 ?tab=alarms 回到默认标签（该标签页不渲染，否则没有激活项）
  get: () => {
    const tab = deviceTabFromQuery(route.query.tab)
    if ((tab === 'subdevices' || tab === 'collector') && modelReady.value && !isGateway.value) return 'latest'
    return tab === 'alarms' && !canReadAlarm.value ? 'latest' : tab
  },
  set: (tab) => {
    void router.replace({ query: deviceTabQuery(route.query, tab) })
  },
})
/** 历史标签初始选中的测点（?props=） */
const historyProps = computed(() => propsFromQuery(route.query.props))

const device = ref<DeviceView | null>(null)
const failed = ref(false)
const productName = ref<string | null>(null)
/** 所属产品是网关类型：显示「子设备」标签 */
const isGateway = ref(false)
const model = ref<PropertyView[]>([])
// 物模型已取回或确定取不到：之前最新值面板不查趋势，避免按错误的测点分类查两次
const modelReady = ref(false)
const values = ref<PointView[]>([])
const lastRefreshed = ref<number | null>(null)
const connectionVisible = ref(false)
const editVisible = ref(false)
const saving = ref(false)
const assignment = ref<DeviceAssignmentView | null>(null)
const assignmentVisible = ref(false)
const assignmentSaving = ref(false)
const sites = ref<SiteView[]>([])
const assets = ref<AssetView[]>([])
const assignmentForm = reactive({ siteCode: '', assetCode: '' })
const editForm = reactive({ name: '', enabled: true })
// 加载设备的请求序号：切换设备后，上一台设备的迟到响应不得写入页面
const loadSeq = createRequestSeq()

/**
 * 加载设备，再并行加载所属产品名称与物模型。设备加载失败时提示并显示结果页；
 * 产品名称与物模型只是辅助展示，失败时静默（名称退回产品 Key，卡片按值本身判断类型）。
 */
async function loadDevice() {
  const id = loadSeq.next()
  let loaded: DeviceView
  try {
    loaded = await deviceApi.get(props.deviceKey)
  } catch (e) {
    if (loadSeq.isLatest(id)) {
      failed.value = true
      ElMessage.error(problemMessage(e))
    }
    return
  }
  if (!loadSeq.isLatest(id)) {
    return
  }
  device.value = loaded
  setName(loaded.name)
  const productKey = loaded.productKey
  const [product, properties] = await Promise.allSettled([productApi.get(productKey), thingModelApi.list(productKey)])
  if (!loadSeq.isLatest(id)) {
    return
  }
  if (product.status === 'fulfilled') {
    productName.value = product.value.name
    isGateway.value = product.value.nodeType === 'GATEWAY'
  }
  if (properties.status === 'fulfilled') {
    model.value = properties.value
  }
  modelReady.value = true
  void loadAssignment()
}

async function loadAssignment() {
  try {
    const [current, siteRows, assetRows] = await Promise.all([
      deviceApi.assignment(props.deviceKey), siteApi.list(), assetApi.list(),
    ])
    assignment.value = current; sites.value = siteRows; assets.value = assetRows
  } catch (e) { ElMessage.error(problemMessage(e)) }
}

function openAssignment() {
  assignmentForm.siteCode = assignment.value?.siteCode ?? sites.value[0]?.code ?? ''
  assignmentForm.assetCode = assignment.value?.assetCode ?? ''
  assignmentVisible.value = true
}

async function saveAssignment() {
  if (!assignmentForm.siteCode) return ElMessage.warning(t('deviceDetail.siteRequired'))
  assignmentSaving.value = true
  try {
    assignment.value = await deviceApi.assign(props.deviceKey, assignmentForm.siteCode, assignmentForm.assetCode || null)
    assignmentVisible.value = false; ElMessage.success(t('deviceDetail.assignmentSaved'))
  } catch (e) { ElMessage.error(problemMessage(e)) } finally { assignmentSaving.value = false }
}

/**
 * 加载最新值并记录刷新时间；用最新的采样时间推进信息卡的「最后上报」。
 * 不处理错误：由轮询吞掉，下一轮继续重试。
 */
async function loadLatest() {
  const key = props.deviceKey
  const res = await deviceApi.latest(key)
  if (key !== props.deviceKey) {
    return
  }
  values.value = res.values
  lastRefreshed.value = Date.now()
  const newest = res.values.reduce((max, v) => Math.max(max, v.ts), 0)
  if (device.value && newest > (device.value.lastReportAt ?? 0)) {
    device.value = { ...device.value, lastReportAt: newest }
  }
}

/** 点击指标卡片：切到历史标签并只选中该测点 */
function openHistory(identifier: string) {
  void router.replace({ query: historyQuery(route.query, identifier) })
}

/** 打开编辑对话框，回填当前名称与启用状态 */
function openEdit() {
  if (!device.value) {
    return
  }
  editForm.name = device.value.name
  editForm.enabled = device.value.status === 'ENABLED'
  editVisible.value = true
}

/**
 * 保存名称与启用状态：名称必填；保存中忽略重复点击；成功后更新信息卡、面包屑并关闭对话框。
 * 保存期间切换到另一台设备时，旧设备的迟到结果（成功或失败）被丢弃，不写页面、不提示，saving 只由当前设备的状态决定。
 */
async function saveEdit() {
  if (saving.value || !device.value) {
    return
  }
  const name = editForm.name.trim()
  if (!name) {
    ElMessage.warning(t('deviceDetail.nameRequired'))
    return
  }
  const key = device.value.deviceKey
  saving.value = true
  try {
    const updated = await deviceApi.update(key, name, editForm.enabled ? 'ENABLED' : 'DISABLED')
    // 保存期间路由已切到另一台设备：结果属于旧设备，不能写到新设备的页面与面包屑上
    if (key !== props.deviceKey) {
      return
    }
    device.value = updated
    setName(updated.name)
    editVisible.value = false
    ElMessage.success(t('common.saved'))
  } catch (e) {
    if (key === props.deviceKey) {
      ElMessage.error(problemMessage(e))
    }
  } finally {
    // 切换设备时 resetForDevice 已复位 saving，旧设备的迟到结果不能再改它
    if (key === props.deviceKey) {
      saving.value = false
    }
  }
}

/** 「更多」菜单：目前只有「退役」 */
function onMore(command: string) {
  if (command === 'retire') retireVisible.value = true
}

/** 退役成功：用服务端返回的设备视图刷新页面（之后写操作全部隐藏） */
function onRetired(updated: DeviceView) {
  device.value = updated
}

/** 凭据 / 固件标签重读了设备视图：更新信息卡；「最后上报」取两者中较新的（最新值轮询可能已推进它） */
function onPanelUpdated(updated: DeviceView) {
  if (updated.deviceKey !== props.deviceKey) return
  const shown = device.value?.lastReportAt ?? null
  const lastReportAt = shown !== null && (updated.lastReportAt ?? 0) < shown ? shown : updated.lastReportAt
  device.value = { ...updated, lastReportAt }
}

/** 切换到另一台设备：面包屑名称与全部页面状态回到初始，再加载新设备及其最新值（骨架屏期间两个标签页面板都已卸载） */
function resetForDevice() {
  setName(null)
  device.value = null
  failed.value = false
  productName.value = null
  isGateway.value = false
  model.value = []
  modelReady.value = false
  values.value = []
  lastRefreshed.value = null
  connectionVisible.value = false
  editVisible.value = false
  saving.value = false
  assignment.value = null
  assignmentVisible.value = false
  retireVisible.value = false
  void loadDevice()
  // 不等下一轮 5 秒轮询，立即取新设备的最新值（失败由下一轮轮询重试）
  void loadLatest().catch(() => {})
}

watch(() => props.deviceKey, resetForDevice)
onMounted(loadDevice)
usePolling(loadLatest, 5000)
</script>

<template>
  <div v-if="device" class="detail">
    <el-alert
      v-if="retired"
      data-test="retired-banner"
      type="info"
      show-icon
      :closable="false"
      :title="$t('deviceDetail.retiredBanner')"
    />
    <DeviceInfoCard
      :device="device"
      :product-name="productName"
      :can-edit="canWrite"
      @connection="connectionVisible = true"
      @edit="openEdit"
    >
      <template #actions-extra>
        <el-dropdown v-if="canWrite" data-test="device-more" trigger="click" @command="onMore">
          <el-button>{{ $t('deviceDetail.more') }}<el-icon class="el-icon--right"><ArrowDown /></el-icon></el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="retire">{{ $t('deviceDetail.retire') }}</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </template>
    </DeviceInfoCard>

    <div class="cd-panel assignment-panel">
      <div><strong>{{ $t('deviceDetail.assignment') }}</strong><div class="cd-muted">{{ $t('deviceDetail.assignmentLine', { site: assignment?.siteCode ?? $t('common.loading'), asset: assignment?.assetCode ?? $t('deviceDetail.unassigned') }) }}</div></div>
      <el-button v-if="canWrite" @click="openAssignment">{{ $t('deviceDetail.reassign') }}</el-button>
    </div>

    <div class="cd-panel">
      <el-tabs v-model="activeTab">
        <el-tab-pane :label="$t('deviceDetail.tabs.latest')" name="latest">
          <LatestValuesPanel
            v-if="activeTab === 'latest'"
            :device-key="device.deviceKey"
            :values="values"
            :model="model"
            :model-ready="modelReady"
            :last-refreshed="lastRefreshed"
            @open-history="openHistory"
          />
        </el-tab-pane>
        <el-tab-pane :label="$t('deviceDetail.tabs.history')" name="history">
          <HistoryPanel
            v-if="activeTab === 'history'"
            :device-key="device.deviceKey"
            :product-key="device.productKey"
            :initial-props="historyProps"
            :can-export="canExportHistory"
          />
        </el-tab-pane>
        <el-tab-pane :label="$t('deviceDetail.tabs.control')" name="control">
          <CommandPanel
            v-if="activeTab === 'control'"
            :device-key="device.deviceKey"
            :product-key="device.productKey"
            :online="device.online"
            :can-command="canCommand"
          />
        </el-tab-pane>
        <el-tab-pane :label="$t('deviceDetail.tabs.shadow')" name="shadow">
          <ShadowPanel
            v-if="activeTab === 'shadow'"
            :device-key="device.deviceKey"
            :product-key="device.productKey"
            :can-command="canCommand"
          />
        </el-tab-pane>
        <el-tab-pane :label="$t('deviceDetail.tabs.credential')" name="credential">
          <CredentialPanel
            v-if="activeTab === 'credential'"
            :device="device"
            :can-rotate="canRotate"
            @updated="onPanelUpdated"
          />
        </el-tab-pane>
        <el-tab-pane v-if="isGateway" :label="$t('deviceDetail.tabs.subdevices')" name="subdevices">
          <SubDevicesPanel v-if="activeTab === 'subdevices'" :device="device" :can-manage="canWrite" />
        </el-tab-pane>
        <el-tab-pane v-if="isGateway" :label="$t('deviceDetail.tabs.collector')" name="collector">
          <CollectorPanel v-if="activeTab === 'collector'" :device="device" :can-manage="canWrite" />
        </el-tab-pane>
        <el-tab-pane :label="$t('deviceDetail.tabs.firmware')" name="firmware">
          <DeviceFirmwarePanel
            v-if="activeTab === 'firmware'"
            :device="device"
            :can-command="canCommand"
            @updated="onPanelUpdated"
          />
        </el-tab-pane>
        <el-tab-pane v-if="canReadAlarm" :label="$t('deviceDetail.tabs.alarms')" name="alarms">
          <DeviceAlarmsPanel v-if="activeTab === 'alarms'" :device-key="device.deviceKey" />
        </el-tab-pane>
      </el-tabs>
    </div>

    <ConnectionDialog v-model="connectionVisible" :product-key="device.productKey" :device-key="device.deviceKey" :protocol="device.productProtocol" />
    <RetireDeviceDialog v-model="retireVisible" :device-key="device.deviceKey" :device-name="device.name" @retired="onRetired" />

    <el-dialog v-model="editVisible" :title="$t('deviceDetail.editTitle')" width="min(440px, 92vw)" :close-on-click-modal="false">
      <el-form label-width="80px" class="edit-form" @submit.prevent="saveEdit">
        <el-form-item :label="$t('common.name')" required>
          <el-input v-model="editForm.name" maxlength="128" />
        </el-form-item>
        <el-form-item :label="$t('deviceDetail.enabled')">
          <el-switch v-model="editForm.enabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">{{ $t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="saving" @click="saveEdit">{{ $t('common.save') }}</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="assignmentVisible" :title="$t('deviceDetail.assignmentTitle')" width="min(440px, 92vw)">
      <el-form label-width="70px">
        <el-form-item :label="$t('deviceDetail.site')" required><el-select v-model="assignmentForm.siteCode" @change="assignmentForm.assetCode = ''"><el-option v-for="x in sites" :key="x.code" :label="x.name" :value="x.code"/></el-select></el-form-item>
        <el-form-item :label="$t('deviceDetail.asset')"><el-select v-model="assignmentForm.assetCode" clearable :placeholder="$t('deviceDetail.noAsset')"><el-option v-for="x in assets.filter(a => a.siteCode === assignmentForm.siteCode)" :key="x.code" :label="x.name" :value="x.code"/></el-select></el-form-item>
      </el-form>
      <template #footer><el-button @click="assignmentVisible = false">{{ $t('common.cancel') }}</el-button><el-button type="primary" :loading="assignmentSaving" @click="saveAssignment">{{ $t('common.save') }}</el-button></template>
    </el-dialog>
  </div>
  <el-result v-else-if="failed" icon="warning" :title="$t('deviceDetail.loadFailedTitle')" :sub-title="$t('deviceDetail.loadFailedSub')">
    <template #extra>
      <el-button type="primary" @click="router.push({ name: 'devices' })">{{ $t('deviceDetail.backToList') }}</el-button>
    </template>
  </el-result>
  <el-skeleton v-else :rows="6" animated />
</template>

<style scoped>
.detail {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-4);
}
.assignment-panel { display:flex; align-items:center; justify-content:space-between; gap:var(--cd-space-3) }
.assignment-panel .cd-muted { margin-top:var(--cd-space-1) }
.el-select { width:100% }
</style>
