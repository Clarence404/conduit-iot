<script setup lang="ts">
/**
 * 新建批量任务向导（V0.4-A3 spec 8.3，路由 /batch-jobs/new，三步）：
 * 1. 选设备：产品 → 范围（全部 / 项目 / 站点 / 资产），实时调用预览显示「将对 N 台设备执行」与前 20 台；预览失败按错误码显示中文并阻止下一步。
 * 2. 设内容：类型四选一。设期望值：勾选可写属性并填值（批量不提供清除）；调用服务：选服务并按参数定义填写；取值控件复用 ParamField。
 *    批量轮换密钥（V0.4-B）：没有内容表单，只显示协议要求提示。批量升级固件（V0.4-C）：选本产品的固件包（版本、大小、上传时间）
 *    与单台有效期，载荷 {packageId, timeoutMinutes}；固件包只在选了该类型时加载，失败显示错误与「重试」，不影响其他类型。类型决定圈选用哪个权限点，所以预览请求带上类型，换类型时重新预览。
 * 3. 执行方式：速率、灰度首批（不灰度 / 5 % / 10 % / 自定义台数，按比例换算为台数后提交）、失败率阈值、截止时间、任务名称；
 *    「开始执行」前弹确认框列出要点，创建成功后进入任务详情，失败按错误码显示中文。
 * 带 ?fromJobId= 进入时以该任务的失败与结果未知设备为目标，并复制其类型、载荷与参数预填；带 ?productKey= 预选产品
 * （产品详情与设备列表的入口）。只有批量任务管理权限的身份可以使用向导。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { batchJobApi } from '@/api/batchJobs'
import { assetApi, projectApi, siteApi } from '@/api/organization'
import { productApi } from '@/api/products'
import { serviceApi } from '@/api/services'
import { thingModelApi } from '@/api/thingModel'
import { firmwareApi } from '@/api/ota'
import { problemMessage } from '@/api/errors'
import type {
  AssetView,
  BatchPreviewView,
  BatchTargetRequest,
  BatchJobType,
  BatchJobView,
  FirmwarePackageView,
  ProductView,
  ProjectView,
  PropertyView,
  ServiceView,
  SiteView,
} from '@/api/types'
import { canarySizeFor, defaultJobName, JOB_TYPE_LABELS, serviceLabel } from '@/utils/batchJob'
import { canManageBatch } from '@/utils/permissions'
import { formatBytes, UPGRADE_TIMEOUT_DEFAULT, UPGRADE_TIMEOUT_MAX, UPGRADE_TIMEOUT_MIN } from '@/utils/ota'
import { formatDateTime } from '@/utils/format'
import { createRequestSeq } from '@/utils/requestSeq'
import { useAuthStore } from '@/stores/auth'
import { batchErrorMessage } from '@/composables/useBatchJobActions'
import PageHeader from '@/components/PageHeader.vue'
import OnlineDot from '@/components/OnlineDot.vue'
import ParamField, { type FieldDef } from '@/components/ParamField.vue'

type ScopeKind = 'all' | 'project' | 'site' | 'asset'
type CanaryChoice = 'none' | '5' | '10' | 'custom'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const allowed = computed(() => canManageBatch(auth.user))

const step = ref(0)

/* ---------- 第 1 步：选设备 ---------- */

/** 每页取的产品数（接口上限 100） */
const PRODUCT_PAGE = 100

/** 翻页取全部产品，避免超过 100 个时下拉里静默缺项 */
async function loadAllProducts(): Promise<ProductView[]> {
  const all: ProductView[] = []
  for (let page = 1; ; page++) {
    const res = await productApi.list(page, PRODUCT_PAGE)
    all.push(...res.items)
    if (res.items.length === 0 || all.length >= res.total) return all
  }
}

const products = ref<ProductView[]>([])
const productKey = ref('')
const scopeKind = ref<ScopeKind>('all')
const scopeCode = ref('')
const projects = ref<ProjectView[]>([])
const sites = ref<SiteView[]>([])
const assets = ref<AssetView[]>([])
/** 以来源任务的失败 / 结果未知设备为目标时的来源任务（此时不能再选范围） */
const fromJob = ref<BatchJobView | null>(null)
const preview = ref<BatchPreviewView | null>(null)
const previewError = ref('')
const previewing = ref(false)
const previewSeq = createRequestSeq()

/** 圈选条件；范围已选类型但还没选具体对象时为 null（不预览） */
const target = computed<BatchTargetRequest | null>(() => {
  if (fromJob.value) return { fromJobId: fromJob.value.id, states: ['FAILED', 'UNKNOWN'] }
  if (scopeKind.value === 'all') return {}
  if (!scopeCode.value) return null
  return { [`${scopeKind.value}Code`]: scopeCode.value }
})

/** 当前范围类型下可选的对象 */
const scopeOptions = computed<{ code: string; name: string }[]>(() => {
  if (scopeKind.value === 'project') return projects.value
  if (scopeKind.value === 'site') return sites.value
  if (scopeKind.value === 'asset') return assets.value
  return []
})

/** 范围的文字说明，用于默认任务名称与确认框 */
const scopeLabel = computed(() => {
  if (fromJob.value) return '失败设备'
  if (scopeKind.value === 'all') return '全部设备'
  return scopeOptions.value.find((o) => o.code === scopeCode.value)?.name ?? scopeCode.value
})

const productName = computed(() => products.value.find((p) => p.productKey === productKey.value)?.name ?? productKey.value)
const count = computed(() => preview.value?.count ?? 0)

/** 范围类型变化：清掉已选对象 */
function onScopeKind() {
  scopeCode.value = ''
}

/** 按当前产品与范围预览圈选；只有最后一次请求的结果能写入，失败时清空预览并显示中文原因 */
async function runPreview() {
  const t = target.value
  if (!productKey.value || t === null) {
    preview.value = null
    previewError.value = ''
    return
  }
  const id = previewSeq.next()
  previewing.value = true
  previewError.value = ''
  try {
    const res = await batchJobApi.preview({ productKey: productKey.value, target: t, type: jobType.value })
    if (!previewSeq.isLatest(id)) return
    preview.value = res
  } catch (e) {
    if (!previewSeq.isLatest(id)) return
    preview.value = null
    previewError.value = batchErrorMessage(e)
  } finally {
    if (previewSeq.isLatest(id)) previewing.value = false
  }
}

/* ---------- 第 2 步：设内容 ---------- */

const jobType = ref<BatchJobType>('SET_DESIRED')
const properties = ref<PropertyView[]>([])
/** 勾选要设置的属性与填写的值（按属性标识） */
const desiredSel = ref<Record<string, boolean>>({})
const desiredVals = ref<Record<string, unknown>>({})
const services = ref<ServiceView[]>([])
const serviceId = ref('')
const serviceVals = ref<Record<string, unknown>>({})
const modelLoading = ref(false)
const modelSeq = createRequestSeq()
/** 批量升级固件：本产品的固件包、所选包与单台有效期（分钟）。固件包只在选了该类型时单独加载，失败不影响其他三种类型 */
const packages = ref<FirmwarePackageView[]>([])
const packagesLoading = ref(false)
/** 固件包已为当前产品加载成功（换产品后重置），避免切换类型时重复请求 */
const packagesLoadedFor = ref('')
const packagesError = ref('')
const packageSeq = createRequestSeq()
const packageId = ref<number | null>(null)
const upgradeTimeout = ref(UPGRADE_TIMEOUT_DEFAULT)
/** 向导里列出的固件包数（接口单页上限） */
const PACKAGE_PAGE = 100
/** 来源任务里要设置的属性标识；物模型加载后与当前可写属性比对，不再可写的被剔除并提示 */
let prefillKeys: string[] = []
const droppedProps = ref<string[]>([])

const currentService = computed(() => services.value.find((s) => s.identifier === serviceId.value) ?? null)
const currentPackage = computed(() => packages.value.find((p) => p.id === packageId.value) ?? null)

/** 属性的取值约束（属性字段名为 minValue / maxValue，转成统一形状） */
function propDef(p: PropertyView): FieldDef {
  return { dataType: p.dataType, min: p.minValue, max: p.maxValue, decimals: p.decimals, enumItems: p.enumItems, unit: p.unit }
}

/** 是否填了值：空串、null、undefined 都算没填（false 与 0 是有效值） */
function filled(v: unknown): boolean {
  return v !== undefined && v !== null && v !== ''
}

/** 已勾选且填了值的期望属性 */
const desiredEntries = computed(() =>
  properties.value.filter((p) => desiredSel.value[p.identifier] && filled(desiredVals.value[p.identifier])),
)

/** 提交的载荷：设期望值为 {desired:{…}}，调用服务为 {service, params:{只含填了的参数}}，轮换密钥为空对象，升级固件为 {packageId, timeoutMinutes} */
const payload = computed<Record<string, unknown>>(() => {
  if (jobType.value === 'ROTATE_SECRET') return {}
  if (jobType.value === 'UPGRADE_FIRMWARE') return { packageId: packageId.value, timeoutMinutes: upgradeTimeout.value }
  if (jobType.value === 'SET_DESIRED') {
    return { desired: Object.fromEntries(desiredEntries.value.map((p) => [p.identifier, desiredVals.value[p.identifier]])) }
  }
  const params: Record<string, unknown> = {}
  for (const p of currentService.value?.inputParams ?? []) {
    if (filled(serviceVals.value[p.identifier])) params[p.identifier] = serviceVals.value[p.identifier]
  }
  return { service: serviceId.value, params }
})

/**
 * 第 2 步是否填写完整：设期望值至少一项；调用服务选了服务且必填参数都填了；轮换密钥没有内容；升级固件选了包，且按该类型
 * 重新预览没有出错（如平台未配置下载地址时 503 OTA_NOT_CONFIGURED，创建也会被拒绝）
 */
const contentValid = computed(() => {
  if (jobType.value === 'ROTATE_SECRET') return true
  if (jobType.value === 'UPGRADE_FIRMWARE') return currentPackage.value !== null && !previewError.value
  if (jobType.value === 'SET_DESIRED') return desiredEntries.value.length > 0
  const s = currentService.value
  return s !== null && s.inputParams.every((p) => !p.required || filled(serviceVals.value[p.identifier]))
})

/** 内容摘要，用于默认名称与确认框 */
const contentText = computed(() => {
  if (jobType.value === 'ROTATE_SECRET') return '在线下发新密钥'
  if (jobType.value === 'UPGRADE_FIRMWARE') return currentPackage.value ? `固件 ${currentPackage.value.version}` : ''
  if (jobType.value === 'SET_DESIRED') {
    return desiredEntries.value.map((p) => `${p.name || p.identifier} = ${desiredVals.value[p.identifier]}`).join('，')
  }
  return currentService.value?.name || serviceId.value
})

/**
 * 加载产品的可写属性与服务，换产品时重置内容；迟到的旧产品响应被丢弃。
 * 默认选中第一个服务；来源任务带来的服务与参数已写入时保留。
 */
async function loadModel() {
  const key = productKey.value
  properties.value = []
  services.value = []
  if (!key) return
  const id = modelSeq.next()
  modelLoading.value = true
  try {
    const [props, svcs] = await Promise.all([thingModelApi.list(key), serviceApi.list(key)])
    if (!modelSeq.isLatest(id)) return
    properties.value = props.filter((p) => p.writable)
    services.value = svcs
    pruneDropped()
    if (!svcs.some((s) => s.identifier === serviceId.value)) {
      serviceId.value = svcs[0]?.identifier ?? ''
      serviceVals.value = {}
    }
  } catch (e) {
    if (modelSeq.isLatest(id)) ElMessage.error(problemMessage(e))
  } finally {
    if (modelSeq.isLatest(id)) modelLoading.value = false
  }
}

/**
 * 加载本产品的固件包（只在类型为「批量升级固件」时调用，同一产品成功后不再重复请求；retry 为 true 时强制重新加载）。
 * 失败时在内容区显示错误与「重试」，不影响其他类型；迟到的旧响应被丢弃；来源任务的固件包已不存在时清空所选包。
 */
async function loadPackages(retry = false) {
  const key = productKey.value
  if (!key || jobType.value !== 'UPGRADE_FIRMWARE') return
  if (!retry && (packagesLoadedFor.value === key || packagesError.value || packagesLoading.value)) return
  const id = packageSeq.next()
  packagesLoading.value = true
  packagesError.value = ''
  try {
    const page = await firmwareApi.list(key, 1, PACKAGE_PAGE)
    if (!packageSeq.isLatest(id)) return
    packages.value = page.items
    packagesLoadedFor.value = key
    if (!page.items.some((p) => p.id === packageId.value)) packageId.value = null
  } catch (e) {
    if (packageSeq.isLatest(id)) packagesError.value = problemMessage(e)
  } finally {
    if (packageSeq.isLatest(id)) packagesLoading.value = false
  }
}

/** 换产品时清空固件包（作废在途请求），当前为升级类型则重新加载 */
function resetPackages() {
  packageSeq.next()
  packages.value = []
  packagesLoadedFor.value = ''
  packagesError.value = ''
  packagesLoading.value = false
  void loadPackages()
}

/**
 * 剔除来源任务中已不可写（或已删除）的属性：从勾选与取值里去掉，并记下标识供页面提示。
 * 只在从来源任务预填后的第一次物模型加载时生效。
 */
function pruneDropped() {
  if (prefillKeys.length === 0) return
  const writable = new Set(properties.value.map((p) => p.identifier))
  const dropped = prefillKeys.filter((k) => !writable.has(k))
  prefillKeys = []
  droppedProps.value = dropped
  for (const k of dropped) {
    delete desiredSel.value[k]
    delete desiredVals.value[k]
  }
}

/** 用户换服务：清空参数，避免把上一个服务的同名参数带过去 */
function onServiceChange() {
  serviceVals.value = {}
}

/** 用户换产品：已填内容属于旧产品，全部清空 */
function onProductChange() {
  prefillKeys = []
  droppedProps.value = []
  desiredSel.value = {}
  desiredVals.value = {}
  serviceId.value = ''
  serviceVals.value = {}
  packageId.value = null
  scopeKind.value = 'all'
  scopeCode.value = ''
}

/* ---------- 第 3 步：执行方式 ---------- */

const rate = ref(10)
const canaryChoice = ref<CanaryChoice>('none')
const canaryCustom = ref(1)
const threshold = ref(20)
const deadlineHours = ref(24)
const jobName = ref('')
let nameTouched = false
const submitting = ref(false)
const submitError = ref('')

/** 所选灰度换算出的首批台数（未做「不小于总数」处理）：按比例向上取整、至少 1 台；不灰度为 0 */
const rawCanary = computed(() => {
  if (canaryChoice.value === 'none') return 0
  if (canaryChoice.value === 'custom') return Math.max(0, canaryCustom.value || 0)
  return canarySizeFor(count.value, Number(canaryChoice.value))
})
/** 首批不少于设备总数时灰度没有意义（暂停时已无剩余设备），按不灰度处理并提示 */
const canaryIgnored = computed(() => rawCanary.value > 0 && rawCanary.value >= count.value)
/** 实际提交的灰度首批台数 */
const canarySize = computed(() => (canaryIgnored.value ? 0 : rawCanary.value))

const autoName = computed(() => defaultJobName(jobType.value, contentText.value, scopeLabel.value, count.value))
watch(
  autoName,
  (v) => {
    if (!nameTouched) jobName.value = v
  },
  { immediate: true },
)

/** 用户编辑过名称后不再自动生成 */
function onNameInput() {
  nameTouched = true
}

/** 确认框要点：对象、内容、速率、灰度、失败率阈值、截止时间 */
function confirmText(): string {
  return [
    `将对 ${productName.value} 的 ${count.value} 台设备（${scopeLabel.value}）${JOB_TYPE_LABELS[jobType.value]}：${contentText.value}`,
    `执行速率 ${rate.value} 台 / 秒`,
    canarySize.value > 0 ? `灰度：首批 ${canarySize.value} 台完成后暂停，确认后继续` : '不灰度，连续执行',
    `失败率超过 ${threshold.value}% 自动暂停`,
    `${deadlineHours.value} 小时内未完成的设备将被跳过`,
    '开始后设备会立即收到下发，已下发的不会撤回',
  ].join('；')
}

/** 确认后创建并开始，成功进入详情；失败按错误码显示中文（同时留在页面上方的提示里） */
async function submit() {
  if (submitting.value || !contentValid.value || target.value === null) return
  submitError.value = ''
  try {
    await ElMessageBox.confirm(confirmText(), '开始执行批量任务', { type: 'warning', confirmButtonText: '开始执行' })
  } catch {
    return
  }
  submitting.value = true
  try {
    const created = await batchJobApi.create({
      name: jobName.value.trim() || autoName.value,
      type: jobType.value,
      productKey: productKey.value,
      target: target.value,
      payload: payload.value,
      rate: rate.value,
      canarySize: canarySize.value,
      failureThreshold: threshold.value,
      deadlineHours: deadlineHours.value,
    })
    ElMessage.success('任务已开始')
    await router.push({ name: 'batch-job-detail', params: { id: created.id } })
  } catch (e) {
    submitError.value = batchErrorMessage(e)
  } finally {
    submitting.value = false
  }
}

/* ---------- 步骤与初始化 ---------- */

const nextDisabled = computed(() => {
  if (step.value === 0) return previewing.value || preview.value === null || preview.value.count === 0
  if (step.value === 1) return !contentValid.value
  return true
})

function next() {
  if (!nextDisabled.value) step.value++
}

/** 把来源任务的类型、载荷与执行参数复制进表单（目标另由 fromJob 决定；灰度不沿用，失败设备重跑一般不需要） */
function applyFromJob(source: BatchJobView) {
  prefillKeys = source.type === 'SET_DESIRED' ? Object.keys(source.payload?.desired ?? {}) : []
  productKey.value = source.productKey
  jobType.value = source.type
  rate.value = source.rate
  threshold.value = source.failureThreshold
  const p = source.payload ?? {}
  if (source.type === 'SET_DESIRED') {
    desiredSel.value = Object.fromEntries(Object.keys(p.desired ?? {}).map((k) => [k, true]))
    desiredVals.value = { ...(p.desired ?? {}) }
  } else if (source.type === 'INVOKE_SERVICE') {
    serviceId.value = p.service ?? ''
    serviceVals.value = { ...(p.params ?? {}) }
  } else if (source.type === 'UPGRADE_FIRMWARE') {
    packageId.value = p.packageId ?? null
    upgradeTimeout.value = p.timeoutMinutes ?? UPGRADE_TIMEOUT_DEFAULT
  }
  // ROTATE_SECRET 没有载荷可复制
}

watch([productKey, jobType, () => JSON.stringify(target.value)], () => void runPreview())
watch(productKey, () => {
  void loadModel()
  resetPackages()
})
watch(jobType, () => void loadPackages())

onMounted(async () => {
  if (!allowed.value) return
  const queryProduct = route.query.productKey
  const fromId = Number(route.query.fromJobId)
  const loads: Promise<unknown>[] = [
    loadAllProducts().then((all) => (products.value = all)),
    projectApi.list().then((r) => (projects.value = r)),
    siteApi.list().then((r) => (sites.value = r)),
    assetApi.list().then((r) => (assets.value = r)),
  ]
  const results = await Promise.allSettled(loads)
  const failedLoad = results.find((r) => r.status === 'rejected')
  if (failedLoad) ElMessage.error(problemMessage((failedLoad as PromiseRejectedResult).reason))
  if (Number.isInteger(fromId) && fromId > 0) {
    try {
      const source = await batchJobApi.get(fromId)
      fromJob.value = source
      applyFromJob(source)
    } catch (e) {
      ElMessage.error(problemMessage(e))
    }
  } else if (typeof queryProduct === 'string' && queryProduct) {
    productKey.value = queryProduct
  }
})

defineExpose({
  step,
  productKey,
  scopeKind,
  scopeCode,
  jobType,
  desiredSel,
  desiredVals,
  serviceId,
  serviceVals,
  packageId,
  canaryChoice,
  jobName,
})
</script>

<template>
  <div>
    <PageHeader title="新建批量任务" subtitle="选设备、设内容、定执行方式：创建后立即开始，可灰度、暂停和取消。" />

    <div class="cd-panel">
      <el-empty v-if="!allowed" data-test="no-permission" description="没有创建批量任务的权限">
        <el-button type="primary" @click="router.push({ name: 'batch-jobs' })">返回列表</el-button>
      </el-empty>
      <template v-else>
        <el-steps :active="step" finish-status="success" align-center class="steps">
          <el-step title="选设备" />
          <el-step title="设内容" />
          <el-step title="执行方式" />
        </el-steps>

        <!-- 第 1 步 -->
        <section v-if="step === 0" class="step-body">
          <el-form label-width="100px" @submit.prevent>
            <el-alert
              v-if="fromJob"
              data-test="from-job"
              type="info"
              show-icon
              :closable="false"
              :title="`目标为任务「${fromJob.name}」中失败与结果未知、且仍启用的设备；类型与内容已按该任务预填，下一步可调整`"
              class="alert"
            />
            <el-form-item label="产品" required>
              <el-select v-model="productKey" placeholder="选择产品" class="wide" :disabled="fromJob !== null" @change="onProductChange">
                <el-option v-for="p in products" :key="p.productKey" :label="p.name" :value="p.productKey" />
              </el-select>
            </el-form-item>
            <el-form-item v-if="!fromJob" label="范围">
              <el-radio-group v-model="scopeKind" @change="onScopeKind">
                <el-radio-button value="all">全部设备</el-radio-button>
                <el-radio-button value="project">项目</el-radio-button>
                <el-radio-button value="site">站点</el-radio-button>
                <el-radio-button value="asset">资产</el-radio-button>
              </el-radio-group>
              <el-select v-if="scopeKind !== 'all'" v-model="scopeCode" filterable placeholder="选择对象" class="wide scope-select">
                <el-option v-for="o in scopeOptions" :key="o.code" :label="`${o.name}（${o.code}）`" :value="o.code" />
              </el-select>
            </el-form-item>
          </el-form>
          <div v-loading="previewing" class="preview">
            <p v-if="previewError" data-test="preview-error" class="error">{{ previewError }}</p>
            <template v-else-if="preview">
              <p data-test="preview-count" class="count">将对 <strong>{{ preview.count }} 台</strong>设备执行</p>
              <el-table v-if="preview.count > 0" data-test="preview-sample" :data="preview.sample" size="small" max-height="320">
                <el-table-column label="设备" min-width="180">
                  <template #default="{ row }">{{ row.name }}</template>
                </el-table-column>
                <el-table-column prop="deviceKey" label="设备 Key" min-width="160" />
                <el-table-column label="在线" width="100">
                  <template #default="{ row }">
                    <OnlineDot v-if="row.online !== null" :online="row.online" />
                    <span v-else class="cd-muted">—</span>
                  </template>
                </el-table-column>
              </el-table>
              <p v-if="preview.count > preview.sample.length" class="cd-muted">仅显示前 {{ preview.sample.length }} 台。</p>
              <p v-if="preview.count === 0" class="error">所选范围内没有可执行的启用设备</p>
            </template>
            <p v-else class="cd-muted">选择产品后显示将执行的设备。</p>
          </div>
        </section>

        <!-- 第 2 步 -->
        <section v-else-if="step === 1" class="step-body">
          <el-form label-width="100px" @submit.prevent>
            <el-form-item label="类型" required>
              <el-radio-group v-model="jobType">
                <el-radio-button value="SET_DESIRED">设期望值</el-radio-button>
                <el-radio-button value="INVOKE_SERVICE">调用服务</el-radio-button>
                <el-radio-button value="ROTATE_SECRET" data-test="type-rotate">批量轮换密钥</el-radio-button>
                <el-radio-button value="UPGRADE_FIRMWARE" data-test="type-upgrade">批量升级固件</el-radio-button>
              </el-radio-group>
            </el-form-item>

            <template v-if="jobType === 'SET_DESIRED'">
              <el-alert
                v-if="droppedProps.length > 0"
                data-test="dropped-props"
                type="warning"
                show-icon
                :closable="false"
                :title="`来源任务中的以下属性已不可写或已删除，未带入：${droppedProps.join('、')}`"
                class="alert"
              />
              <el-empty v-if="!modelLoading && properties.length === 0" description="该产品没有可写属性，先在物模型中把属性设为可写" :image-size="64" />
              <el-form-item
                v-for="p in properties"
                :key="p.identifier"
                :data-test="`prop-${p.identifier}`"
                :label="p.name && p.name !== p.identifier ? `${p.name}（${p.identifier}）` : p.identifier"
              >
                <el-checkbox v-model="desiredSel[p.identifier]" class="check">设置</el-checkbox>
                <ParamField v-if="desiredSel[p.identifier]" v-model="desiredVals[p.identifier]" :def="propDef(p)" />
              </el-form-item>
              <p v-if="properties.length > 0" class="cd-muted note">与其他人对同一设备的修改按「后写为准」合并，只改这里勾选的属性。</p>
            </template>

            <el-alert
              v-else-if="jobType === 'ROTATE_SECRET'"
              data-test="rotate-hint"
              type="info"
              show-icon
              :closable="false"
              title="设备需支持在线轮换协议（接入文档「在线轮换密钥」）"
              class="alert"
            >
              <p class="rotate-line">平台为每台设备生成新密钥，用当前密钥派生的密钥加密后经 MQTT 下发；设备保存后回确认，再用新密钥重连即完成，旧密钥随之失效。</p>
              <p class="rotate-line">2 分钟内没有确认的设备计为失败；离线设备等上线后再轮换，到截止仍离线的跳过。</p>
              <p class="rotate-line">在线轮换不能用于已泄露的密钥，怀疑泄露请到设备详情「凭据」逐台重置密钥。</p>
            </el-alert>

            <template v-else-if="jobType === 'UPGRADE_FIRMWARE'">
              <el-alert
                data-test="upgrade-hint"
                type="info"
                show-icon
                :closable="false"
                title="设备需支持 OTA 协议（接入文档「OTA 固件升级」）"
                class="alert"
              >
                <p class="rotate-line">平台向每台设备下发升级通知，设备经 HTTP 下载、校验后安装，重启后上报新版本即为成功。</p>
                <p class="rotate-line">已是目标版本的设备跳过；2 分钟内没有响应的设备计为失败；离线设备等上线后再升级，到截止仍离线的跳过。</p>
              </el-alert>
              <el-alert
                v-if="previewError"
                data-test="upgrade-preview-error"
                type="error"
                show-icon
                :closable="false"
                :title="previewError"
                class="alert"
              />
              <el-alert
                v-if="packagesError"
                data-test="packages-error"
                type="error"
                show-icon
                :closable="false"
                :title="`固件包加载失败：${packagesError}`"
                class="alert"
              >
                <el-button data-test="packages-retry" size="small" @click="loadPackages(true)">重试</el-button>
              </el-alert>
              <el-skeleton v-else-if="packagesLoading && packages.length === 0" :rows="2" animated />
              <el-empty v-else-if="packages.length === 0" description="该产品还没有固件包，请先在产品详情「固件」标签上传" :image-size="64" />
              <template v-else>
                <el-form-item label="固件包" required>
                  <el-radio-group v-model="packageId" class="package-list">
                    <el-radio v-for="p in packages" :key="p.id" :data-test="`package-${p.id}`" :value="p.id">
                      <strong>{{ p.version }}</strong>
                      <span class="cd-muted hint">{{ formatBytes(p.size) }} · {{ formatDateTime(p.createdAt) }}</span>
                    </el-radio>
                  </el-radio-group>
                </el-form-item>
                <el-form-item label="单台有效期">
                  <el-input-number
                    v-model="upgradeTimeout"
                    data-test="upgrade-timeout"
                    :min="UPGRADE_TIMEOUT_MIN"
                    :max="UPGRADE_TIMEOUT_MAX"
                    controls-position="right"
                  />
                  <span class="cd-muted hint">分钟；超过后下载失效，未完成的记为结果未知（不超过任务截止时间）</span>
                </el-form-item>
              </template>
            </template>

            <template v-else>
              <el-empty v-if="!modelLoading && services.length === 0" description="该产品尚未定义服务" :image-size="64" />
              <template v-else>
                <el-form-item label="服务" required>
                  <el-select v-model="serviceId" class="wide" @change="onServiceChange">
                    <el-option v-for="s in services" :key="s.identifier" :label="serviceLabel(s)" :value="s.identifier" />
                  </el-select>
                  <span v-if="currentService" class="cd-muted hint">超时 {{ currentService.timeoutSeconds }} 秒</span>
                </el-form-item>
                <template v-if="currentService">
                  <el-form-item
                    v-for="p in currentService.inputParams"
                    :key="`${currentService.identifier}.${p.identifier}`"
                    :data-test="`param-${p.identifier}`"
                    :label="p.name && p.name !== p.identifier ? `${p.name}（${p.identifier}）` : p.identifier"
                    :required="p.required"
                  >
                    <ParamField v-model="serviceVals[p.identifier]" :def="p" />
                  </el-form-item>
                  <p v-if="currentService.inputParams.length === 0" class="cd-muted note">该服务没有参数。</p>
                </template>
              </template>
            </template>
          </el-form>
        </section>

        <!-- 第 3 步 -->
        <section v-else class="step-body">
          <el-alert v-if="submitError" data-test="submit-error" type="error" show-icon :closable="false" :title="submitError" class="alert" />
          <el-form label-width="120px" @submit.prevent>
            <el-form-item label="执行速率">
              <el-input-number v-model="rate" :min="1" :max="100" controls-position="right" />
              <span class="cd-muted hint">台 / 秒</span>
            </el-form-item>
            <el-form-item label="灰度首批">
              <el-radio-group v-model="canaryChoice">
                <el-radio-button value="none">不灰度</el-radio-button>
                <el-radio-button value="5">5 %</el-radio-button>
                <el-radio-button value="10">10 %</el-radio-button>
                <el-radio-button value="custom">自定义台数</el-radio-button>
              </el-radio-group>
              <el-input-number v-if="canaryChoice === 'custom'" v-model="canaryCustom" :min="1" :max="Math.max(count, 1)" controls-position="right" class="custom" />
              <span data-test="canary-size" class="cd-muted hint">
                {{ canarySize > 0 ? `首批 ${canarySize} 台，完成后暂停等你确认` : '连续执行，不暂停' }}
              </span>
              <p v-if="canaryIgnored" data-test="canary-ignored" class="cd-muted note-inline">
                首批台数不小于设备总数（{{ count }} 台），灰度没有意义，已按不灰度处理。
              </p>
            </el-form-item>
            <el-form-item label="失败率阈值">
              <el-input-number v-model="threshold" :min="0" :max="100" controls-position="right" />
              <span class="cd-muted hint">% 已结束设备的失败率超过该值自动暂停</span>
            </el-form-item>
            <el-form-item label="截止时间">
              <el-input-number v-model="deadlineHours" :min="1" :max="72" controls-position="right" />
              <span class="cd-muted hint">小时后未完成的设备被跳过</span>
            </el-form-item>
            <el-form-item label="任务名称" required>
              <el-input v-model="jobName" maxlength="64" show-word-limit class="name-input" @input="onNameInput" />
            </el-form-item>
          </el-form>
        </section>

        <div class="footer">
          <el-button @click="router.push({ name: 'batch-jobs' })">取消</el-button>
          <el-button v-if="step > 0" data-test="prev" @click="step--">上一步</el-button>
          <el-button v-if="step < 2" data-test="next" type="primary" :disabled="nextDisabled" @click="next">下一步</el-button>
          <el-button v-else data-test="submit" type="primary" :loading="submitting" :disabled="!contentValid || !jobName.trim()" @click="submit">开始执行</el-button>
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.steps {
  max-width: 640px;
  margin: var(--cd-space-2) auto var(--cd-space-4, 20px);
}
.step-body {
  max-width: 860px;
  margin: 0 auto;
}
.wide {
  width: 280px;
}
.scope-select {
  margin-left: 12px;
}
.alert {
  margin-bottom: var(--cd-space-3);
}
.preview {
  margin-top: var(--cd-space-2);
  min-height: 60px;
}
.count {
  margin: 0 0 var(--cd-space-2);
}
.error {
  color: var(--el-color-danger);
}
.hint {
  margin-left: 8px;
}
.note-inline {
  margin: 4px 0 0;
  width: 100%;
}
.note {
  margin: 0 0 var(--cd-space-2) 100px;
}
.rotate-line {
  margin: 4px 0 0;
}
.check {
  margin-right: 12px;
}
.package-list {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--cd-space-1);
}
.custom {
  margin-left: 12px;
}
.name-input {
  max-width: 520px;
}
.footer {
  display: flex;
  justify-content: flex-end;
  gap: var(--cd-space-2);
  margin-top: var(--cd-space-4, 20px);
  padding-top: var(--cd-space-3);
  border-top: 1px solid var(--el-border-color-lighter);
}
</style>
