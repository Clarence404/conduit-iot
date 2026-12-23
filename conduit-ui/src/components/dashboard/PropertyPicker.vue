<script setup lang="ts">
/**
 * 仪表盘属性选择器（V0.6-A spec 5.6）：列出所选设备所属产品（deviceKey）或给定产品（productKey）的物模型属性，
 * numericOnly 时只列 DOUBLE / INT（仪表、柱状图）。单选时发出 meta（所选属性的物模型信息，取不到为 null），
 * 供阈值显隐与折线「最多两种单位」规则使用。物模型经 utils/deviceProperties 缓存，同一产品只请求一次。
 * 已选但物模型里已没有的属性仍显示其标识（属性被删除后组件照常可编辑）。
 */
import { computed, ref, watch } from 'vue'
import type { PropertyView } from '@/api/types'
import { useI18n } from 'vue-i18n'
import { loadDeviceProperties, loadProductProperties } from '@/utils/deviceProperties'
import { createRequestSeq } from '@/utils/requestSeq'

const props = withDefaults(
  defineProps<{
    modelValue: string | string[] | null
    deviceKey?: string | null
    productKey?: string | null
    multiple?: boolean
    multipleLimit?: number
    numericOnly?: boolean
    placeholder?: string
  }>(),
  { deviceKey: null, productKey: null, multiple: false, multipleLimit: 0, numericOnly: false, placeholder: undefined },
)
const emit = defineEmits<{ 'update:modelValue': [value: string | string[] | null]; meta: [meta: PropertyView | null] }>()

const { t } = useI18n()
const properties = ref<PropertyView[]>([])
const loading = ref(false)
/** 取物模型失败（设备已删除或无权等） */
const failed = ref(false)
const seq = createRequestSeq()

const NUMERIC = ['DOUBLE', 'INT']

const visible = computed(() => (props.numericOnly ? properties.value.filter((p) => NUMERIC.includes(p.dataType)) : properties.value))

const options = computed(() => {
  const list = visible.value.map((p) => ({ value: p.identifier, label: p.unit ? t('dashboard.picker.propertyWithUnit', { name: p.name, identifier: p.identifier, unit: p.unit }) : t('common.named', { name: p.name, identifier: p.identifier }) }))
  const v = props.modelValue
  for (const id of Array.isArray(v) ? v : v ? [v] : []) {
    if (!list.some((o) => o.value === id)) list.push({ value: id, label: id })
  }
  return list
})

/** 单选时发出所选属性的物模型信息 */
function emitMeta() {
  if (props.multiple) return
  const v = props.modelValue
  emit('meta', (typeof v === 'string' && properties.value.find((p) => p.identifier === v)) || null)
}

/** 按设备或产品取物模型（先发后到的旧响应丢弃） */
async function load() {
  const id = seq.next()
  failed.value = false
  if (!props.deviceKey && !props.productKey) {
    properties.value = []
    emitMeta()
    return
  }
  loading.value = true
  try {
    const list = props.productKey ? await loadProductProperties(props.productKey) : await loadDeviceProperties(props.deviceKey!)
    if (!seq.isLatest(id)) return
    properties.value = list
  } catch {
    if (!seq.isLatest(id)) return
    properties.value = []
    failed.value = true
  } finally {
    if (seq.isLatest(id)) loading.value = false
  }
  emitMeta()
}

function onChange(v: string | string[] | null) {
  emit('update:modelValue', props.multiple ? (Array.isArray(v) ? v : []) : ((v || null) as string | null))
}

watch(() => [props.deviceKey, props.productKey], () => void load(), { immediate: true })
watch(() => props.modelValue, emitMeta)

defineExpose({ options })
</script>

<template>
  <el-select
    class="property-picker"
    data-test="property-select"
    :model-value="modelValue ?? (multiple ? [] : '')"
    :multiple="multiple"
    :multiple-limit="multipleLimit"
    :loading="loading"
    :disabled="!deviceKey && !productKey"
    filterable
    :placeholder="failed ? $t('dashboard.picker.deviceUnavailable') : !deviceKey && !productKey ? $t('dashboard.picker.chooseDeviceFirst') : (placeholder ?? $t('dashboard.picker.selectProperty'))"
    @update:model-value="onChange"
  >
    <el-option v-for="o in options" :key="o.value" :label="o.label" :value="o.value" />
  </el-select>
</template>

<style scoped>
.property-picker {
  width: 100%;
}
</style>
