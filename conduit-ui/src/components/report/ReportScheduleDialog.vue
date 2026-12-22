<script setup lang="ts">
/**
 * 报表计划新建 / 编辑对话框（V0.6-C spec 4.1、7.1、11）：名称、说明、类型（编辑时只读）、范围（共享 OrgTreeSelect，全租户 / 项目 / 站点，
 * 不可选资产；全租户只给租户级 report.manage）、频率 + 星期 + 时间 + 时区（可搜索的 IANA 列表，选站点时预填站点时区）。
 * 按类型切换参数区：告警汇总选级别（不选 = 全部）；设备状态无参数，说明「生成时刻的设备状态快照」；遥测选产品 → 设备（按产品与范围
 * 从设备列表接口远程搜索，最多 20 台；改范围后按新范围复查已选设备，范围外的移除并提示）→ 测点（物模型中非 TEXT，最多 8 个）。收件人：用户多选（候选人接口，最多 20 个，未填邮箱的标注
 * 「未填邮箱，收不到」）+ 另填邮箱（标签输入，最多 10 个，旁注外发提示）。选满上限后禁用继续选择并提示。
 * 保存前就地校验（邮箱正则与服务端一致，另排除 , ; < >）；保存提示「保存后报表将以你的权限生成」；409 REPORT_VERSION_CONFLICT 提示谁改过并重新加载最新内容。
 */
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  createReportSchedule,
  getReportSchedule,
  reportRecipientCandidates,
  updateReportSchedule,
  type RecipientCandidate,
  type RecipientQuery,
  type ReportFrequency,
  type ReportParams,
  type ReportSchedule,
  type ReportScheduleInput,
  type ReportType,
} from '@/api/reports'
import type { AlarmSeverity } from '@/api/alarms'
import { siteApi } from '@/api/organization'
import { productApi } from '@/api/products'
import { deviceApi } from '@/api/devices'
import type { OrgRef, ProductView, PropertyView, SiteView } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { hasPermission } from '@/utils/permissions'
import { dashboardScopeInput, scopeParams } from '@/utils/orgScope'
import { loadProductProperties } from '@/utils/deviceProperties'
import { createRequestSeq } from '@/utils/requestSeq'
import {
  DEFAULT_TIMEZONE,
  FREQUENCY_OPTIONS,
  REPORT_LIMITS,
  REPORT_TYPE_LABELS,
  SEVERITY_OPTIONS,
  WEEKDAY_LABELS,
  reportErrorMessage,
  reportTimeZones,
  reportVersionConflict,
} from '@/utils/report'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'

const props = defineProps<{
  modelValue: boolean
  /** 编辑的计划 id；新建为 null */
  scheduleId: number | null
}>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; saved: [schedule: ReportSchedule] }>()

const auth = useAuthStore()

const TYPE_OPTIONS = (Object.keys(REPORT_TYPE_LABELS) as ReportType[]).map((value) => ({ value, label: REPORT_TYPE_LABELS[value] }))
const WEEKDAY_OPTIONS = [1, 2, 3, 4, 5, 6, 7].map((value) => ({ value, label: `周${WEEKDAY_LABELS[value]}` }))
const TIME_ZONES = reportTimeZones()
const EMAIL_PATTERN = /^[^\s@,;<>]+@[^\s@,;<>]+\.[^\s@,;<>]+$/
/** 设备搜索每次取回的台数 */
const DEVICE_PAGE = 20

interface Form {
  name: string
  description: string
  type: ReportType
  scope: OrgRef | null
  frequency: ReportFrequency
  weekday: number | null
  sendTime: string
  timezone: string
  severities: AlarmSeverity[]
  productKey: string
  deviceKeys: string[]
  properties: string[]
  recipients: string[]
  extraEmails: string[]
}

/** 能否选全租户：租户级 report.manage（shadow 下为租户管理员） */
const canTenantWide = computed(() => hasPermission(auth.user, 'report.manage', true))

function blankForm(): Form {
  return {
    name: '',
    description: '',
    type: 'ALARM_SUMMARY',
    scope: canTenantWide.value ? { type: 'TENANT' } : null,
    frequency: 'DAILY',
    weekday: 1,
    sendTime: '08:00',
    timezone: DEFAULT_TIMEZONE,
    severities: [],
    productKey: '',
    deviceKeys: [],
    properties: [],
    recipients: [],
    extraEmails: [],
  }
}

const form = reactive<Form>(blankForm())
/** 编辑时打开（或冲突后重新加载）时的版本 */
const version = ref<number | null>(null)
const loading = ref(false)
const saving = ref(false)
const formError = ref('')
/** 正在用计划内容填表：此时范围、产品变化不触发预填时区与清空选择 */
let filling = false

const editing = computed(() => props.scheduleId !== null)

const visible = computed({
  get: () => props.modelValue,
  set: (v: boolean) => emit('update:modelValue', v),
})

/* ---------- 打开与填表 ---------- */

/** 用计划视图填表 */
async function fill(s: ReportSchedule): Promise<void> {
  filling = true
  Object.assign(form, {
    name: s.name,
    description: s.description ?? '',
    type: s.type,
    scope: s.scope.type === 'TENANT' ? { type: 'TENANT' } : { type: s.scope.type, code: s.scope.code ?? '' },
    frequency: s.frequency,
    weekday: s.weekday ?? 1,
    sendTime: s.sendTime,
    timezone: s.timezone,
    severities: [...(s.params.severities ?? [])],
    productKey: s.params.productKey ?? '',
    deviceKeys: [...(s.params.deviceKeys ?? [])],
    properties: [...(s.params.properties ?? [])],
    recipients: s.recipients.map((r) => r.username),
    extraEmails: [...s.extraEmails],
  } satisfies Form)
  for (const r of s.recipients) recipientLabels.set(r.username, r.displayName ? `${r.displayName}（${r.username}）` : r.username)
  version.value = s.version
  await nextTick()
  filling = false
  await Promise.all([loadCandidates(), loadTelemetryOptions()])
}

/** 打开对话框：新建清空表单，编辑取最新的计划 */
async function open(): Promise<void> {
  formError.value = ''
  version.value = null
  if (props.scheduleId === null) {
    filling = true
    Object.assign(form, blankForm())
    await nextTick()
    filling = false
    await Promise.all([loadCandidates(), loadTelemetryOptions()])
    return
  }
  loading.value = true
  try {
    await fill(await getReportSchedule(props.scheduleId))
  } catch (e) {
    formError.value = reportErrorMessage(e)
  } finally {
    loading.value = false
  }
}

watch(
  () => props.modelValue,
  (v) => {
    if (v) void open()
  },
  { immediate: true },
)

/* ---------- 时区：站点范围预填站点时区 ---------- */

let sitesRequest: Promise<SiteView[]> | null = null

/** 站点列表（含时区），对话框内只取一次；失败下次再取 */
function loadSites(): Promise<SiteView[]> {
  sitesRequest ??= siteApi.list().catch((e: unknown) => {
    sitesRequest = null
    throw e
  })
  return sitesRequest
}

watch(
  () => form.scope,
  async (scope) => {
    if (filling) return
    void loadCandidates()
    if (form.type === 'TELEMETRY') {
      void searchDevices('')
      void pruneDevicesToScope()
    }
    if (scope?.type !== 'SITE' || !scope.code) return
    try {
      const site = (await loadSites()).find((s) => s.code === scope.code)
      if (site?.timezone && form.scope?.code === scope.code) form.timezone = site.timezone
    } catch {
      // 取不到站点时区时保留当前时区
    }
  },
)

/* ---------- 遥测：产品 → 设备 → 测点 ---------- */

const products = ref<ProductView[]>([])
const productProperties = ref<PropertyView[]>([])
const deviceResults = ref<{ value: string; label: string }[]>([])
const deviceLoading = ref(false)
/** 已知设备名称：给已选但不在本次搜索结果里的设备显示名称 */
const deviceNames = reactive(new Map<string, string>())
const deviceSeq = createRequestSeq()
const propertySeq = createRequestSeq()

/** 遥测参数区需要的产品列表与当前产品的物模型 */
async function loadTelemetryOptions(): Promise<void> {
  if (form.type !== 'TELEMETRY') return
  if (products.value.length === 0) {
    try {
      products.value = (await productApi.list(1, 100)).items
    } catch {
      // 产品下拉为空，可重新打开再试
    }
  }
  await Promise.all([loadProperties(), searchDevices('')])
}

/** 取当前产品的物模型（经缓存） */
async function loadProperties(): Promise<void> {
  const id = propertySeq.next()
  if (!form.productKey) {
    productProperties.value = []
    return
  }
  try {
    const list = await loadProductProperties(form.productKey)
    if (propertySeq.isLatest(id)) productProperties.value = list
  } catch {
    if (propertySeq.isLatest(id)) productProperties.value = []
  }
}

/** 按产品、范围与关键字查设备列表（先发后到的旧响应丢弃） */
async function searchDevices(keyword: string): Promise<void> {
  if (!form.productKey) {
    deviceResults.value = []
    return
  }
  const id = deviceSeq.next()
  deviceLoading.value = true
  try {
    const res = await deviceApi.list({
      productKey: form.productKey,
      keyword: keyword.trim() || undefined,
      ...scopeParams(form.scope),
      sort: 'name',
      page: 1,
      size: DEVICE_PAGE,
    })
    if (!deviceSeq.isLatest(id)) return
    for (const d of res.items) deviceNames.set(d.deviceKey, d.name)
    deviceResults.value = res.items.map((d) => ({ value: d.deviceKey, label: `${d.name}（${d.deviceKey}）` }))
  } catch {
    if (deviceSeq.isLatest(id)) deviceResults.value = []
  } finally {
    if (deviceSeq.isLatest(id)) deviceLoading.value = false
  }
}

const pruneSeq = createRequestSeq()
/** 范围变化后移除了不在新范围内的已选设备时的提示；空串不显示 */
const devicesPrunedNotice = ref('')

/**
 * 范围变化后按新范围逐台复查已选设备（每台按 Key 查一次，已选最多 20 台），不在新范围内的移除并提示——否则保存得 400
 * INVALID_REPORT_PARAMS。查询失败时保留原选择，由服务端校验。先发后到的旧响应丢弃。
 */
async function pruneDevicesToScope(): Promise<void> {
  devicesPrunedNotice.value = ''
  const keys = [...form.deviceKeys]
  if (form.type !== 'TELEMETRY' || !form.productKey || keys.length === 0) return
  const id = pruneSeq.next()
  const productKey = form.productKey
  const scope = scopeParams(form.scope)
  try {
    const found = await Promise.all(keys.map(async (k) => {
      const res = await deviceApi.list({ productKey, keyword: k, ...scope, page: 1, size: 100 })
      return res.items.some((d) => d.deviceKey === k)
    }))
    if (!pruneSeq.isLatest(id)) return
    const removed = new Set(keys.filter((_, i) => !found[i]))
    if (removed.size === 0) return
    form.deviceKeys = form.deviceKeys.filter((k) => !removed.has(k))
    devicesPrunedNotice.value = `已移除 ${removed.size} 台不在新范围内的设备`
  } catch {
    // 查询失败：保留原选择
  }
}

/** 设备下拉选项：搜索结果 + 不在结果里的已选设备 */
const deviceOptions = computed(() => {
  const keys = new Set(deviceResults.value.map((o) => o.value))
  const extra = form.deviceKeys
    .filter((k) => !keys.has(k))
    .map((k) => ({ value: k, label: deviceNames.has(k) ? `${deviceNames.get(k)}（${k}）` : k }))
  return [...deviceResults.value, ...extra]
})

/** 测点下拉选项：物模型中非 TEXT 的属性 + 物模型里已没有的已选测点（显示标识） */
const propertyOptions = computed(() => {
  const list = productProperties.value
    .filter((p) => p.dataType !== 'TEXT')
    .map((p) => ({ value: p.identifier, label: p.unit ? `${p.name}（${p.identifier}，${p.unit}）` : `${p.name}（${p.identifier}）` }))
  for (const id of form.properties) {
    if (!list.some((o) => o.value === id)) list.push({ value: id, label: id })
  }
  return list
})

watch(
  () => form.type,
  () => {
    if (filling) return
    void loadCandidates()
    void loadTelemetryOptions()
  },
)

watch(
  () => form.productKey,
  () => {
    if (filling) return
    form.deviceKeys = []
    devicesPrunedNotice.value = ''
    form.properties = []
    void loadProperties()
    void searchDevices('')
  },
)

/* ---------- 收件人 ---------- */

const candidates = ref<RecipientCandidate[]>([])
const candidateLoading = ref(false)
/** 已知用户的显示文案（候选人与计划里已有的收件人） */
const recipientLabels = reactive(new Map<string, string>())
const candidateSeq = createRequestSeq()

/** 当前类型与范围下的候选人查询参数 */
function candidateQuery(keyword?: string): RecipientQuery {
  const scope = form.scope
  const q: RecipientQuery = { type: form.type, scopeType: 'TENANT' }
  if (scope && scope.type !== 'TENANT' && scope.code) {
    q.scopeType = scope.type === 'PROJECT' ? 'PROJECT' : 'SITE'
    q.scopeCode = scope.code
  }
  if (keyword?.trim()) q.keyword = keyword.trim()
  return q
}

/** 取候选人（范围未选时不取）；失败保留原列表 */
async function loadCandidates(keyword?: string): Promise<void> {
  if (!form.scope) {
    candidates.value = []
    return
  }
  const id = candidateSeq.next()
  candidateLoading.value = true
  try {
    const list = await reportRecipientCandidates(candidateQuery(keyword))
    if (!candidateSeq.isLatest(id)) return
    for (const c of list) recipientLabels.set(c.username, c.displayName ? `${c.displayName}（${c.username}）` : c.username)
    candidates.value = list
  } catch {
    // 下拉保留原有候选
  } finally {
    if (candidateSeq.isLatest(id)) candidateLoading.value = false
  }
}

/** 收件人下拉选项：候选人（标注未填邮箱）+ 不在候选里的已选用户 */
const recipientOptions = computed(() => {
  const list = candidates.value.map((c) => ({ value: c.username, label: recipientLabels.get(c.username) ?? c.username, noEmail: !c.hasEmail }))
  for (const u of form.recipients) {
    if (!list.some((o) => o.value === u)) list.push({ value: u, label: recipientLabels.get(u) ?? u, noEmail: false })
  }
  return list
})

/** 已选但未填邮箱的收件人（收不到邮件） */
const noEmailSelected = computed(() =>
  recipientOptions.value.filter((o) => o.noEmail && form.recipients.includes(o.value)).map((o) => o.label),
)

/* ---------- 保存 ---------- */

/** 按类型组装参数 */
function buildParams(): ReportParams {
  switch (form.type) {
    case 'ALARM_SUMMARY':
      return form.severities.length ? { severities: [...form.severities] } : {}
    case 'DEVICE_STATUS':
      return {}
    case 'TELEMETRY':
      return { productKey: form.productKey, deviceKeys: [...form.deviceKeys], properties: [...form.properties] }
  }
}

/** 就地校验；返回错误文案，通过为空串 */
function validate(): string {
  const name = form.name.trim()
  if (!name || [...name].length > 64) return '名称须为 1～64 字'
  if ([...form.description.trim()].length > 256) return '说明不能超过 256 字'
  if (!form.scope || (form.scope.type === 'TENANT' && !canTenantWide.value)) return '请选择项目或站点'
  if (form.frequency === 'WEEKLY' && !form.weekday) return '请选择星期'
  if (!/^([01]\d|2[0-3]):[0-5]\d$/.test(form.sendTime ?? '')) return '请选择发送时间'
  if (!form.timezone) return '请选择时区'
  if (form.type === 'TELEMETRY') {
    if (!form.productKey) return '请选择产品'
    if (form.deviceKeys.length === 0) return '请至少选择 1 台设备'
    if (form.properties.length === 0) return '请至少选择 1 个测点'
  }
  const bad = form.extraEmails.find((e) => e.length > 254 || !EMAIL_PATTERN.test(e))
  if (bad) return `另填邮箱格式不正确：${bad}`
  return ''
}

/** 请求体（新建与修改共用；修改另加 expectedVersion） */
function payload(): ReportScheduleInput {
  const description = form.description.trim()
  return {
    name: form.name.trim(),
    description: description || null,
    type: form.type,
    params: buildParams(),
    scope: dashboardScopeInput(form.scope),
    frequency: form.frequency,
    weekday: form.frequency === 'WEEKLY' ? form.weekday : null,
    sendTime: form.sendTime,
    timezone: form.timezone,
    recipients: [...form.recipients],
    extraEmails: [...form.extraEmails],
  }
}

/** 保存：校验 → 新建或修改；版本冲突时提示并重新加载 */
async function save(): Promise<void> {
  const error = validate()
  formError.value = error
  if (error) return
  saving.value = true
  try {
    const saved =
      props.scheduleId === null
        ? await createReportSchedule(payload())
        : await updateReportSchedule(props.scheduleId, { ...payload(), expectedVersion: version.value ?? 0 })
    ElMessage.success(props.scheduleId === null ? '已创建' : '已保存')
    emit('saved', saved)
    visible.value = false
  } catch (e) {
    const conflict = reportVersionConflict(e)
    if (conflict && props.scheduleId !== null) {
      ElMessage.warning(`报表计划已被 ${conflict.updatedByName ?? '其他人'} 修改，已重新加载最新内容，请确认后再保存`)
      try {
        await fill(await getReportSchedule(props.scheduleId))
      } catch (reloadError) {
        formError.value = reportErrorMessage(reloadError)
      }
    } else {
      formError.value = reportErrorMessage(e)
    }
  } finally {
    saving.value = false
  }
}

defineExpose({ form, propertyOptions, recipientOptions, formError, save })
</script>

<template>
  <el-dialog v-model="visible" :title="editing ? '编辑报表' : '新建报表'" width="640px" append-to-body destroy-on-close>
    <el-form v-loading="loading" label-width="84px" @submit.prevent="save">
      <el-form-item label="名称" required>
        <el-input v-model="form.name" maxlength="64" show-word-limit placeholder="如：华东告警周报" />
      </el-form-item>
      <el-form-item label="说明">
        <el-input v-model="form.description" type="textarea" :rows="2" maxlength="256" show-word-limit />
      </el-form-item>
      <el-form-item label="类型" required>
        <span v-if="editing" data-test="type-readonly">{{ REPORT_TYPE_LABELS[form.type] }}<span class="cd-muted hint-inline">（创建后不可修改）</span></span>
        <el-radio-group v-else v-model="form.type" data-test="type">
          <el-radio-button v-for="o in TYPE_OPTIONS" :key="o.value" :value="o.value">{{ o.label }}</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="范围" required>
        <OrgTreeSelect
          v-model="form.scope"
          :levels="['PROJECT', 'SITE']"
          :allow-tenant="canTenantWide"
          :placeholder="canTenantWide ? '全租户' : '选择项目或站点'"
        />
      </el-form-item>
      <el-form-item label="频率" required>
        <div class="row">
          <el-radio-group v-model="form.frequency">
            <el-radio-button v-for="o in FREQUENCY_OPTIONS" :key="o.value" :value="o.value">{{ o.label }}</el-radio-button>
          </el-radio-group>
          <el-select v-if="form.frequency === 'WEEKLY'" v-model="form.weekday" class="weekday" aria-label="星期">
            <el-option v-for="o in WEEKDAY_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
          <span v-if="form.frequency === 'MONTHLY'" class="cd-muted">每月 1 日</span>
          <el-time-picker v-model="form.sendTime" format="HH:mm" value-format="HH:mm" :clearable="false" class="time" aria-label="发送时间" />
        </div>
        <div class="cd-muted hint">报表覆盖上一个完整的日 / 周（周一至周日）/ 月，按下方时区计算。</div>
      </el-form-item>
      <el-form-item label="时区" required>
        <el-select v-model="form.timezone" filterable class="wide" aria-label="时区">
          <el-option v-for="z in TIME_ZONES" :key="z" :label="z" :value="z" />
        </el-select>
      </el-form-item>

      <el-form-item v-if="form.type === 'ALARM_SUMMARY'" label="级别">
        <div data-test="params-alarm">
          <el-checkbox-group v-model="form.severities">
            <el-checkbox v-for="o in SEVERITY_OPTIONS" :key="o.value" :value="o.value">{{ o.label }}</el-checkbox>
          </el-checkbox-group>
          <div class="cd-muted hint">不选即全部级别；报表列出周期内开启的告警。</div>
        </div>
      </el-form-item>
      <el-form-item v-else-if="form.type === 'DEVICE_STATUS'" label="内容">
        <div data-test="params-device" class="cd-muted hint">生成时刻的设备状态快照（不是周期末的状态），列出范围内的全部设备。</div>
      </el-form-item>
      <template v-else>
        <div data-test="params-telemetry">
          <el-form-item label="产品" required>
            <el-select v-model="form.productKey" filterable placeholder="选择产品" class="wide" aria-label="产品">
              <el-option v-for="p in products" :key="p.productKey" :label="p.name" :value="p.productKey" />
            </el-select>
          </el-form-item>
          <el-form-item label="设备" required>
            <el-select
              v-model="form.deviceKeys"
              data-test="devices"
              multiple
              filterable
              remote
              :remote-method="searchDevices"
              :loading="deviceLoading"
              :multiple-limit="REPORT_LIMITS.devices"
              :disabled="!form.productKey"
              placeholder="搜索设备名称或 Key"
              class="wide"
              aria-label="设备"
            >
              <el-option v-for="o in deviceOptions" :key="o.value" :label="o.label" :value="o.value" />
            </el-select>
            <div v-if="form.deviceKeys.length >= REPORT_LIMITS.devices" data-test="limit-devices" class="limit">
              最多选择 {{ REPORT_LIMITS.devices }} 台设备，已选满
            </div>
            <div v-if="devicesPrunedNotice" data-test="devices-pruned" class="limit">{{ devicesPrunedNotice }}</div>
          </el-form-item>
          <el-form-item label="测点" required>
            <el-select
              v-model="form.properties"
              data-test="properties"
              multiple
              filterable
              :multiple-limit="REPORT_LIMITS.properties"
              :disabled="!form.productKey"
              placeholder="选择测点（不含文本类型）"
              class="wide"
              aria-label="测点"
            >
              <el-option v-for="o in propertyOptions" :key="o.value" :label="o.label" :value="o.value" />
            </el-select>
            <div v-if="form.properties.length >= REPORT_LIMITS.properties" data-test="limit-properties" class="limit">
              最多选择 {{ REPORT_LIMITS.properties }} 个测点，已选满
            </div>
            <div class="cd-muted hint">日报按小时、周报与月报按天汇总；无数据的时段留空，不写 0。</div>
          </el-form-item>
        </div>
      </template>

      <el-form-item label="收件人">
        <el-select
          v-model="form.recipients"
          data-test="recipients"
          multiple
          filterable
          remote
          :remote-method="loadCandidates"
          :loading="candidateLoading"
          :multiple-limit="REPORT_LIMITS.recipients"
          placeholder="搜索用户（只列出有权查看该类数据的用户）"
          class="wide"
          aria-label="收件人"
        >
          <el-option v-for="o in recipientOptions" :key="o.value" :label="o.label" :value="o.value">
            <span>{{ o.label }}</span>
            <el-tag v-if="o.noEmail" size="small" type="warning" class="no-email" disable-transitions>未填邮箱，收不到</el-tag>
          </el-option>
        </el-select>
        <div v-if="form.recipients.length >= REPORT_LIMITS.recipients" data-test="limit-recipients" class="limit">
          最多选择 {{ REPORT_LIMITS.recipients }} 个用户，已选满
        </div>
        <div v-if="noEmailSelected.length" class="limit">未填邮箱，收不到：{{ noEmailSelected.join('、') }}</div>
        <div class="cd-muted hint">用户要退订请由管理者从这里移除。</div>
      </el-form-item>
      <el-form-item label="另填邮箱">
        <el-select
          v-model="form.extraEmails"
          data-test="extra-emails"
          multiple
          filterable
          allow-create
          default-first-option
          :reserve-keyword="false"
          :multiple-limit="REPORT_LIMITS.emails"
          placeholder="输入邮箱后回车"
          no-data-text="输入邮箱后回车"
          class="wide"
          aria-label="另填邮箱"
        />
        <div v-if="form.extraEmails.length >= REPORT_LIMITS.emails" data-test="limit-emails" class="limit">
          最多填写 {{ REPORT_LIMITS.emails }} 个邮箱，已填满
        </div>
        <div class="external">报表内容将发送到平台外的地址</div>
      </el-form-item>

      <el-alert title="保存后报表将以你的权限生成" type="info" :closable="false" show-icon class="owner-hint" />
      <el-alert v-if="formError" :title="formError" type="error" :closable="false" show-icon />
    </el-form>
    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="saving" data-test="save" @click="save">保存</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.weekday {
  width: 96px;
}
.time {
  width: 120px;
}
.wide {
  width: 100%;
}
.hint {
  width: 100%;
  font-size: 12px;
  line-height: 1.5;
}
.hint-inline {
  margin-left: 4px;
  font-size: 12px;
}
.limit,
.external {
  width: 100%;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-color-warning);
}
.no-email {
  margin-left: 8px;
}
.owner-hint {
  margin-bottom: 8px;
}
</style>
