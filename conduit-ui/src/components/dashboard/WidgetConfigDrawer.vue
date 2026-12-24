<script setup lang="ts">
/**
 * 仪表盘组件配置抽屉（V0.6-A spec 5.3、5.6）：「添加组件」选类型 → 配置表单；点组件的「配置」修改，「删除组件」发出 remove。
 * - 设备只能从设备列表接口选（DevicePicker，只列看得到的设备）；属性取所选设备产品的物模型（PropertyPicker）；
 *   范围用共享组件 OrgTreeSelect（组件范围可到资产，提供「全租户」）；
 * - 前端按 spec 5.2 / 5.3 同一规则校验（validateLayout，服务端为准），另有必填项提示；不合格时「保存」不可用并说明原因；
 * - 折线最多两种单位：单位取各序列属性的物模型单位，出现第三种不能保存（取数时的兜底见 LineWidget）；单位还在读取或无法确定
 *   （设备查不到、属性已删除）时同样不能保存并说明；
 * - 文本限 2000 字、纯文本显示；可选的单位、小数位、标题留空即不写入布局（取物模型缺省）；
 * - 抽屉内即时预览：组件按当前表单渲染（标题、文本等立即变化），取数用独立的 useDashboardData（配置停止输入 400 毫秒后再取，不自动轮询）；
 * - 新组件放在全部组件的下方（placeAtBottom），id 取 nextWidgetId；修改保留 id 与位置。
 */
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import type { AlarmSeverity } from '@/api/alarms'
import type { DashboardTimeRange, DashboardWidget, WidgetThresholds, WidgetType } from '@/api/dashboards'
import { productApi } from '@/api/products'
import type { OrgRef, ProductView, PropertyView } from '@/api/types'
import { useDashboardData } from '@/composables/useDashboardData'
import { WIDGET_TYPES as TYPES, widgetTypeLabel, nextWidgetId, placeAtBottom, validateLayout } from '@/utils/dashboardLayout'
import { clearPropertyCache, loadDeviceProperties } from '@/utils/deviceProperties'
import { useI18n } from 'vue-i18n'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'
import DevicePicker from './DevicePicker.vue'
import PropertyPicker from './PropertyPicker.vue'
import WidgetView from './WidgetView.vue'

const props = defineProps<{
  modelValue: boolean
  /** 要修改的组件；null 为新增 */
  widget: DashboardWidget | null
  /** 看板当前的全部组件（新组件的位置与 id） */
  widgets: DashboardWidget[]
  /** 生效的时间范围（折线预览） */
  range: DashboardTimeRange
}>()
const emit = defineEmits<{ 'update:modelValue': [visible: boolean]; save: [widget: DashboardWidget]; remove: [id: string] }>()

/** 各类型新组件的缺省尺寸 [w, h] */
const DEFAULT_SIZE: Record<WidgetType, [number, number]> = {
  VALUE: [6, 4],
  GAUGE: [6, 6],
  LINE: [12, 8],
  BAR: [12, 8],
  DEVICE_STATUS: [6, 5],
  DEVICE_TABLE: [12, 8],
  ALARM_LIST: [12, 8],
  TEXT: [6, 4],
}
const { t } = useI18n()
const SEVERITY_OPTIONS: readonly AlarmSeverity[] = ['CRITICAL', 'MAJOR', 'MINOR']
const NUMERIC = ['DOUBLE', 'INT']
const MAX_TEXT = 2000
const MAX_SERIES = 8

/** 序列行标识的递增序号 */
let seriesKey = 0
function newSeries(deviceKey: string | null = null, property: string | null = null, label = ''): SeriesForm {
  return { key: ++seriesKey, deviceKey, property, label }
}

/** 折线的一条序列（表单） */
interface SeriesForm {
  /** 行的稳定标识（v-for key；不进布局） */
  key: number
  deviceKey: string | null
  property: string | null
  label: string
}

/** 表单：覆盖全部类型的字段，按类型取用 */
interface Form {
  type: WidgetType | null
  title: string
  deviceKey: string | null
  property: string | null
  unit: string
  decimals: number | null
  thrEnabled: boolean
  thrDirection: 'ABOVE' | 'BELOW'
  thrWarning: number | null
  thrCritical: number | null
  min: number | null
  max: number | null
  series: SeriesForm[]
  barProduct: string | null
  deviceKeys: string[]
  sort: 'NONE' | 'DESC' | 'ASC'
  scope: OrgRef | null
  productKey: string | null
  properties: string[]
  limit: number | null
  severities: AlarmSeverity[]
  text: string
}

function emptyForm(): Form {
  return {
    type: null, title: '', deviceKey: null, property: null, unit: '', decimals: null,
    thrEnabled: false, thrDirection: 'ABOVE', thrWarning: null, thrCritical: null, min: null, max: null,
    series: [newSeries()], barProduct: null, deviceKeys: [], sort: 'NONE',
    scope: { type: 'TENANT' }, productKey: null, properties: [], limit: null, severities: [], text: '',
  }
}

const form = reactive<Form>(emptyForm())
const isNew = computed(() => props.widget === null)
/** 单值类组件所选属性的物模型信息（阈值只对数值属性启用） */
const valueMeta = ref<PropertyView | null>(null)
const products = ref<ProductView[]>([])

/** 有限数字或 undefined */
function num(v: number | null | undefined): number | undefined {
  return typeof v === 'number' && Number.isFinite(v) ? v : undefined
}

/** 从已有组件填表单 */
function fill(w: DashboardWidget) {
  const f = emptyForm()
  f.type = w.type
  f.title = w.title ?? ''
  switch (w.type) {
    case 'VALUE':
    case 'GAUGE': {
      f.deviceKey = w.config.deviceKey
      f.property = w.config.property
      f.unit = w.config.unit ?? ''
      f.decimals = w.config.decimals ?? null
      const t = w.config.thresholds
      if (t) Object.assign(f, { thrEnabled: true, thrDirection: t.direction, thrWarning: t.warning ?? null, thrCritical: t.critical ?? null })
      if (w.type === 'GAUGE') Object.assign(f, { min: w.config.min, max: w.config.max })
      break
    }
    case 'LINE':
      f.series = w.config.series.map((s) => newSeries(s.deviceKey, s.property, s.label ?? ''))
      break
    case 'BAR':
      Object.assign(f, { property: w.config.property, deviceKeys: [...w.config.deviceKeys], sort: w.config.sort, unit: w.config.unit ?? '', decimals: w.config.decimals ?? null })
      break
    case 'DEVICE_STATUS':
      f.scope = { ...w.config.scope }
      break
    case 'DEVICE_TABLE':
      Object.assign(f, { scope: { ...w.config.scope }, productKey: w.config.productKey, properties: [...w.config.properties], limit: w.config.limit ?? null })
      break
    case 'ALARM_LIST':
      Object.assign(f, { scope: { ...w.config.scope }, severities: [...(w.config.severities ?? [])], limit: w.config.limit ?? null })
      break
    case 'TEXT':
      f.text = w.config.text
      break
  }
  Object.assign(form, f)
}

/** 打开时按 widget 重置表单（新增为空表单）；清物模型缓存，保证看到的是当前物模型 */
function reset() {
  clearPropertyCache()
  valueMeta.value = null
  if (props.widget) fill(props.widget)
  else Object.assign(form, emptyForm())
}

/** 新增时选择类型：换类型清空与类型相关的配置，保留标题 */
function selectType(t: WidgetType) {
  if (form.type === t) return
  const title = form.title
  Object.assign(form, emptyForm(), { type: t, title })
  valueMeta.value = null
}

function addSeries() {
  if (form.series.length < MAX_SERIES) form.series.push(newSeries())
}

function removeSeries(i: number) {
  form.series.splice(i, 1)
}

/* ---------- 组装与校验 ---------- */

/** 新组件的位置（放在最下方）；放不下为 null */
const newPosition = computed(() => {
  if (!form.type) return null
  const [w, h] = DEFAULT_SIZE[form.type]
  const p = placeAtBottom(props.widgets, w, h)
  return p ? { ...p, w, h } : null
})

/** 阈值：未启用、或所选属性不是数值时不写入 */
function thresholds(): WidgetThresholds | undefined {
  if (!form.thrEnabled) return undefined
  if (valueMeta.value && !NUMERIC.includes(valueMeta.value.dataType)) return undefined
  const t: WidgetThresholds = { direction: form.thrDirection }
  const warning = num(form.thrWarning)
  const critical = num(form.thrCritical)
  if (warning !== undefined) t.warning = warning
  if (critical !== undefined) t.critical = critical
  return t
}

/** 把可选显示项（单位、小数位）按「留空即不写入」放进 config */
function display(c: Record<string, unknown>) {
  const unit = form.unit.trim()
  if (unit) c.unit = unit
  const decimals = num(form.decimals)
  if (decimals !== undefined) c.decimals = decimals
}

/** 按表单组装组件；没选类型或新组件放不下时为 null */
const built = computed<DashboardWidget | null>(() => {
  const type = form.type
  if (!type) return null
  const box = props.widget ? { x: props.widget.x, y: props.widget.y, w: props.widget.w, h: props.widget.h } : newPosition.value
  if (!box) return null
  let config: Record<string, unknown>
  switch (type) {
    case 'VALUE':
    case 'GAUGE':
      config = { deviceKey: form.deviceKey ?? '', property: form.property ?? '' }
      if (type === 'GAUGE') Object.assign(config, { min: num(form.min), max: num(form.max) })
      display(config)
      if (thresholds()) config.thresholds = thresholds()
      break
    case 'LINE':
      config = {
        series: form.series.map((s) => {
          const label = s.label.trim()
          return { deviceKey: s.deviceKey ?? '', property: s.property ?? '', ...(label ? { label } : {}) }
        }),
      }
      break
    case 'BAR':
      config = { property: form.property ?? '', deviceKeys: [...form.deviceKeys], sort: form.sort }
      display(config)
      break
    case 'DEVICE_STATUS':
      config = { scope: form.scope ?? { type: 'TENANT' } }
      break
    case 'DEVICE_TABLE':
      config = { scope: form.scope ?? { type: 'TENANT' }, productKey: form.productKey ?? '', properties: [...form.properties] }
      if (num(form.limit) !== undefined) config.limit = num(form.limit)
      break
    case 'ALARM_LIST':
      config = { scope: form.scope ?? { type: 'TENANT' } }
      if (form.severities.length > 0) config.severities = [...form.severities]
      if (num(form.limit) !== undefined) config.limit = num(form.limit)
      break
    case 'TEXT':
      config = { text: form.text }
      break
  }
  const title = form.title.trim()
  const id = props.widget?.id ?? nextWidgetId(props.widgets)
  return { id, type, ...(title ? { title } : {}), ...box, config } as unknown as DashboardWidget
})

/** 折线各序列的「设备|属性」：单位按它解析 */
const unitKeys = computed(() => (form.type === 'LINE' ? form.series.map((s) => `${s.deviceKey ?? ''}|${s.property ?? ''}`) : []))
/** 已解析的单位：keys 为解析时的 unitKeys（JSON），units 逐条为物模型单位（'' 为无单位），取不到为 null */
const resolvedUnits = ref<{ keys: string; units: (string | null)[] }>({ keys: '[]', units: [] })
let unitSeq = 0
watch(
  unitKeys,
  async (keys) => {
    const seq = ++unitSeq
    const units = await Promise.all(
      keys.map(async (k): Promise<string | null> => {
        const i = k.indexOf('|')
        const deviceKey = k.slice(0, i)
        const property = k.slice(i + 1)
        if (!deviceKey || !property) return null
        try {
          const p = (await loadDeviceProperties(deviceKey)).find((x) => x.identifier === property)
          return p ? (p.unit ?? '') : null
        } catch {
          return null
        }
      }),
    )
    if (seq === unitSeq) resolvedUnits.value = { keys: JSON.stringify(keys), units }
  },
  { immediate: true },
)

/** 单位还在读取（序列刚改过、物模型请求未返回） */
const unitsLoading = computed(() => resolvedUnits.value.keys !== JSON.stringify(unitKeys.value))
/** 折线用到的不同单位（按出现顺序；取不到的不计入） */
const lineUnits = computed(() => [...new Set(resolvedUnits.value.units.filter((u): u is string => u !== null))])

/** 折线用到的单位列表文字（无单位用词条） */
function unitList(): string {
  return lineUnits.value.map((u) => u || t('dashboard.drawer.noUnit')).join(t('common.listSeparator'))
}

/** 表单错误：必填项提示 → 折线单位 → 与服务端同口径的布局校验；合法为 null */
const formError = computed<string | null>(() => {
  const type = form.type
  if (!type) return t('dashboard.drawer.error.chooseType')
  if (isNew.value && !newPosition.value) return t('dashboard.drawer.error.noRoom')
  if ([...form.title.trim()].length > 64) return t('dashboard.drawer.error.titleTooLong')
  switch (type) {
    case 'VALUE':
    case 'GAUGE':
      if (!form.deviceKey) return t('dashboard.drawer.error.chooseDevice')
      if (!form.property) return t('dashboard.drawer.error.chooseProperty')
      if (type === 'GAUGE') {
        if (num(form.min) === undefined || num(form.max) === undefined) return t('dashboard.drawer.error.rangeRequired')
        if (!(num(form.min)! < num(form.max)!)) return t('dashboard.drawer.error.maxGtMin')
      }
      if (thresholds() && num(form.thrWarning) === undefined && num(form.thrCritical) === undefined) return t('dashboard.drawer.error.thresholdRequired')
      break
    case 'LINE': {
      if (form.series.length === 0) return t('dashboard.drawer.error.seriesRequired')
      const i = form.series.findIndex((s) => !s.deviceKey || !s.property)
      if (i >= 0) return t('dashboard.drawer.error.seriesIncomplete', { n: i + 1 })
      // 单位未知时无法判断「最多两种单位」，不允许保存
      if (unitsLoading.value) return t('dashboard.drawer.error.unitsLoading')
      const unknown = resolvedUnits.value.units.findIndex((u) => u === null)
      if (unknown >= 0) return t('dashboard.drawer.error.unitUnknown', { n: unknown + 1 })
      if (lineUnits.value.length > 2) {
        return t('dashboard.drawer.error.tooManyUnits', { units: unitList() })
      }
      break
    }
    case 'BAR':
      if (form.deviceKeys.length === 0) return t('dashboard.drawer.error.chooseDevice')
      if (!form.property) return t('dashboard.drawer.error.chooseProperty')
      break
    case 'DEVICE_STATUS':
    case 'ALARM_LIST':
      if (!form.scope) return t('dashboard.drawer.error.chooseScope')
      break
    case 'DEVICE_TABLE':
      if (!form.scope) return t('dashboard.drawer.error.chooseScope')
      if (!form.productKey) return t('dashboard.drawer.error.chooseProduct')
      break
    case 'TEXT':
      if (!form.text) return t('dashboard.drawer.error.textRequired')
      if ([...form.text].length > MAX_TEXT) return t('dashboard.drawer.error.textTooLong', { max: MAX_TEXT })
      break
  }
  const error = built.value ? validateLayout({ widgets: [built.value] }) : null
  return error ? error.replace(/^widgets\[0\]\.?/, '') || error : null
})

/* ---------- 预览 ---------- */

/** 预览取数用的组件：配置合法且停止输入 400 毫秒后才更新，避免每个按键都取一次数 */
const previewData = ref<DashboardWidget[]>([])
const previewRefresh = ref<'off'>('off')
const { latest, tables, round, refreshNow } = useDashboardData(previewData, previewRefresh)
let debounce: ReturnType<typeof setTimeout> | null = null
watch(
  [built, formError, () => props.modelValue],
  () => {
    if (debounce) clearTimeout(debounce)
    const next = props.modelValue && built.value && !formError.value ? [built.value] : []
    if (next.length === 0) {
      previewData.value = []
      return
    }
    debounce = setTimeout(() => {
      previewData.value = next
    }, 400)
  },
  { deep: true },
)
onBeforeUnmount(() => {
  if (debounce) clearTimeout(debounce)
})

/* ---------- 打开、保存、删除 ---------- */

watch(
  () => [props.modelValue, props.widget] as const,
  ([open]) => {
    if (open) reset()
  },
  { immediate: true },
)

/** DEVICE_TABLE 的产品下拉 */
watch(
  () => form.type,
  async (t) => {
    if ((t === 'DEVICE_TABLE' || t === 'BAR') && products.value.length === 0) {
      try {
        products.value = (await productApi.list(1, 100)).items
      } catch {
        products.value = []
      }
    }
  },
  { immediate: true },
)

function close() {
  emit('update:modelValue', false)
}

function save() {
  if (formError.value || !built.value) return
  emit('save', built.value)
  close()
}

function remove() {
  if (props.widget) emit('remove', props.widget.id)
}

defineExpose({ form, formError, built })
</script>

<template>
  <el-drawer :model-value="modelValue" :title="isNew ? $t('dashboard.addWidget') : $t('dashboard.drawer.configureTitle')" size="560px" @update:model-value="emit('update:modelValue', $event)">
    <div class="drawer-body">
      <div v-if="isNew" class="types">
        <button
          v-for="t in TYPES"
          :key="t"
          type="button"
          class="type"
          :class="{ active: form.type === t }"
          :data-test="`type-${t}`"
          @click="selectType(t)"
        >
          {{ widgetTypeLabel(t) }}
        </button>
      </div>
      <div v-else class="cd-muted current-type">{{ $t('dashboard.drawer.typeLine', { type: form.type ? widgetTypeLabel(form.type) : '' }) }}</div>

      <el-form v-if="form.type" label-width="80px" class="config-form" @submit.prevent>
        <el-form-item :label="$t('dashboard.drawer.title')" data-test="title-input">
          <el-input v-model="form.title" maxlength="64" show-word-limit :placeholder="$t('dashboard.drawer.titlePlaceholder')" />
        </el-form-item>

        <template v-if="form.type === 'VALUE' || form.type === 'GAUGE'">
          <el-form-item :label="$t('dashboard.drawer.device')" required>
            <DevicePicker v-model="form.deviceKey" />
          </el-form-item>
          <el-form-item :label="$t('dashboard.drawer.property')" required>
            <PropertyPicker v-model="form.property" :device-key="form.deviceKey" :numeric-only="form.type === 'GAUGE'" @meta="valueMeta = $event" />
          </el-form-item>
          <el-form-item v-if="form.type === 'GAUGE'" :label="$t('dashboard.drawer.gaugeRange')" required>
            <el-input-number v-model="form.min" :controls="false" :placeholder="$t('dashboard.drawer.min')" class="num" />
            <span class="sep">{{ $t('dashboard.drawer.rangeSeparator') }}</span>
            <el-input-number v-model="form.max" :controls="false" :placeholder="$t('dashboard.drawer.max')" class="num" />
          </el-form-item>
          <el-form-item :label="$t('dashboard.drawer.unit')">
            <el-input v-model="form.unit" maxlength="16" :placeholder="$t('dashboard.drawer.unitPlaceholder')" class="short" />
          </el-form-item>
          <el-form-item :label="$t('dashboard.drawer.decimals')">
            <el-input-number v-model="form.decimals" :min="0" :max="6" :step="1" step-strictly :placeholder="$t('dashboard.drawer.decimalsPlaceholder')" class="num" />
          </el-form-item>
          <el-form-item v-if="!valueMeta || NUMERIC.includes(valueMeta.dataType)" :label="$t('dashboard.drawer.threshold')">
            <div class="thresholds">
              <el-switch v-model="form.thrEnabled" :active-text="$t('dashboard.drawer.thresholdColor')" />
              <template v-if="form.thrEnabled">
                <el-select v-model="form.thrDirection" class="direction">
                  <el-option :label="$t('dashboard.drawer.above')" value="ABOVE" />
                  <el-option :label="$t('dashboard.drawer.below')" value="BELOW" />
                </el-select>
                <el-input-number v-model="form.thrWarning" :controls="false" :placeholder="$t('dashboard.drawer.warning')" class="num" />
                <el-input-number v-model="form.thrCritical" :controls="false" :placeholder="$t('dashboard.drawer.critical')" class="num" />
              </template>
            </div>
          </el-form-item>
        </template>

        <template v-else-if="form.type === 'LINE'">
          <el-form-item :label="$t('dashboard.drawer.series')" required>
            <div class="series">
              <div v-for="(s, i) in form.series" :key="s.key" class="series-row" data-test="series-row">
                <DevicePicker v-model="s.deviceKey" />
                <div class="series-sub">
                  <PropertyPicker v-model="s.property" :device-key="s.deviceKey" />
                  <el-input v-model="s.label" maxlength="64" :placeholder="$t('dashboard.drawer.seriesName')" />
                  <el-button link type="danger" :disabled="form.series.length <= 1" @click="removeSeries(i)">{{ $t('common.delete') }}</el-button>
                </div>
              </div>
              <el-button :disabled="form.series.length >= MAX_SERIES" data-test="add-series" @click="addSeries">{{ $t('dashboard.drawer.addSeries', { n: form.series.length, max: MAX_SERIES }) }}</el-button>
              <div class="cd-muted hint">{{ lineUnits.length ? $t('dashboard.drawer.unitHintCurrent', { units: unitList() }) : $t('dashboard.drawer.unitHint') }}</div>
            </div>
          </el-form-item>
        </template>

        <template v-else-if="form.type === 'BAR'">
          <el-form-item :label="$t('dashboard.drawer.product')">
            <el-select v-model="form.barProduct" clearable :placeholder="$t('dashboard.drawer.barProductPlaceholder')" class="full">
              <el-option v-for="p in products" :key="p.productKey" :label="p.name" :value="p.productKey" />
            </el-select>
          </el-form-item>
          <el-form-item :label="$t('dashboard.drawer.device')" required>
            <DevicePicker v-model="form.deviceKeys" multiple :multiple-limit="20" :product-key="form.barProduct" :placeholder="$t('dashboard.drawer.barDevicePlaceholder')" />
          </el-form-item>
          <el-form-item :label="$t('dashboard.drawer.property')" required>
            <PropertyPicker v-model="form.property" :product-key="form.barProduct" :device-key="form.deviceKeys[0] ?? null" numeric-only />
          </el-form-item>
          <el-form-item :label="$t('dashboard.drawer.sort')">
            <el-radio-group v-model="form.sort">
              <el-radio value="NONE">{{ $t('dashboard.drawer.sortNone') }}</el-radio>
              <el-radio value="DESC">{{ $t('dashboard.drawer.sortDesc') }}</el-radio>
              <el-radio value="ASC">{{ $t('dashboard.drawer.sortAsc') }}</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item :label="$t('dashboard.drawer.unit')">
            <el-input v-model="form.unit" maxlength="16" :placeholder="$t('dashboard.drawer.unitPlaceholder')" class="short" />
          </el-form-item>
          <el-form-item :label="$t('dashboard.drawer.decimals')">
            <el-input-number v-model="form.decimals" :min="0" :max="6" :step="1" step-strictly :placeholder="$t('dashboard.drawer.decimalsPlaceholder')" class="num" />
          </el-form-item>
        </template>

        <template v-else-if="form.type === 'DEVICE_STATUS' || form.type === 'DEVICE_TABLE' || form.type === 'ALARM_LIST'">
          <el-form-item :label="$t('dashboard.drawer.scope')" required>
            <OrgTreeSelect v-model="form.scope" :levels="['PROJECT', 'SITE', 'ASSET']" allow-tenant :placeholder="$t('dashboard.drawer.selectScope')" />
          </el-form-item>
          <template v-if="form.type === 'DEVICE_TABLE'">
            <el-form-item :label="$t('dashboard.drawer.product')" required>
              <el-select v-model="form.productKey" :placeholder="$t('dashboard.drawer.selectProduct')" class="full" @change="form.properties = []">
                <el-option v-for="p in products" :key="p.productKey" :label="p.name" :value="p.productKey" />
              </el-select>
            </el-form-item>
            <el-form-item :label="$t('dashboard.drawer.propertyColumns')">
              <PropertyPicker v-model="form.properties" :product-key="form.productKey" multiple :multiple-limit="6" :placeholder="$t('dashboard.drawer.propertyColumnsPlaceholder')" />
            </el-form-item>
            <el-form-item :label="$t('dashboard.drawer.deviceCount')">
              <el-input-number v-model="form.limit" :min="1" :max="50" :step="1" step-strictly placeholder="20" class="num" />
              <span class="cd-muted hint inline">{{ $t('dashboard.drawer.deviceCountHint') }}</span>
            </el-form-item>
          </template>
          <template v-if="form.type === 'ALARM_LIST'">
            <el-form-item :label="$t('dashboard.drawer.severity')">
              <el-checkbox-group v-model="form.severities">
                <el-checkbox v-for="s in SEVERITY_OPTIONS" :key="s" :value="s">{{ $t(`alarm.severity.${s}`) }}</el-checkbox>
              </el-checkbox-group>
              <span class="cd-muted hint inline">{{ $t('dashboard.drawer.severityHint') }}</span>
            </el-form-item>
            <el-form-item :label="$t('dashboard.drawer.limit')">
              <el-input-number v-model="form.limit" :min="1" :max="20" :step="1" step-strictly placeholder="10" class="num" />
            </el-form-item>
          </template>
        </template>

        <template v-else-if="form.type === 'TEXT'">
          <el-form-item :label="$t('dashboard.drawer.text')" required data-test="text-input">
            <el-input v-model="form.text" type="textarea" :rows="6" :maxlength="MAX_TEXT" show-word-limit :placeholder="$t('dashboard.drawer.textPlaceholder')" />
          </el-form-item>
        </template>
      </el-form>

      <el-alert v-if="formError" data-test="drawer-error" :title="formError" type="warning" :closable="false" show-icon />

      <div v-if="form.type" class="preview-head cd-muted">{{ $t('dashboard.drawer.preview') }}</div>
      <div v-if="form.type" class="preview" data-test="widget-preview">
        <WidgetView
          v-if="built && !formError"
          :widget="built"
          :latest="latest"
          :tables="tables"
          :round="round"
          :range="range"
          :refresh-ms="null"
          @retry="refreshNow"
        />
        <el-empty v-else :image-size="48" :description="$t('dashboard.drawer.previewEmpty')" />
      </div>
    </div>
    <template #footer>
      <div class="footer">
        <el-button v-if="!isNew" data-test="drawer-remove" type="danger" plain @click="remove">{{ $t('dashboard.deleteWidgetTitle') }}</el-button>
        <span class="spacer" />
        <el-button @click="close">{{ $t('common.cancel') }}</el-button>
        <el-button data-test="drawer-save" type="primary" :disabled="Boolean(formError)" @click="save">{{ isNew ? $t('dashboard.drawer.add') : $t('common.confirm') }}</el-button>
      </div>
    </template>
  </el-drawer>
</template>

<style scoped>
.drawer-body {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-3);
}
.types {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: var(--cd-space-2);
}
.type {
  padding: 8px 4px;
  font-size: 13px;
  color: var(--el-text-color-regular);
  background: var(--el-fill-color-blank);
  border: 1px solid var(--el-border-color);
  border-radius: var(--cd-radius);
  cursor: pointer;
}
.type:hover {
  border-color: var(--el-color-primary-light-5);
}
.type.active {
  color: var(--el-color-primary);
  border-color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}
.current-type {
  font-size: 13px;
}
.num {
  width: 120px;
}
.short {
  width: 160px;
}
.full {
  width: 100%;
}
.sep {
  margin: 0 var(--cd-space-2);
  color: var(--el-text-color-secondary);
}
.thresholds {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-2);
}
.direction {
  width: 100px;
}
.series {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-2);
  width: 100%;
}
.series-row {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: var(--cd-space-2);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--cd-radius);
}
.series-sub {
  display: grid;
  grid-template-columns: 1fr 1fr auto;
  gap: var(--cd-space-2);
}
.hint {
  font-size: 12px;
  line-height: 1.5;
}
.hint.inline {
  margin-left: var(--cd-space-2);
}
.preview-head {
  font-size: 12px;
  margin-bottom: calc(-1 * var(--cd-space-2));
}
.preview {
  height: 240px;
}
.footer {
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
}
.footer .el-button + .el-button {
  margin-left: 0;
}
.spacer {
  flex: 1;
}
</style>
