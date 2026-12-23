<script setup lang="ts">
/**
 * 仪表盘设备选择器（V0.6-A spec 5.6）：按产品筛选 + 关键字搜索，选项只来自设备列表接口（服务端按调用者范围过滤，
 * 只能选看得到的设备；不允许手填设备 Key）。每次取按名称排序的前 20 台；单选或多选（multipleLimit 限定台数）。
 * - productKey 给定时固定按该产品筛选、不显示产品下拉；否则显示产品下拉（可不选）；
 * - 已选但不在当前结果里的设备（翻页外、编辑已有组件）按设备详情补上名称；查不到（已删除或无权）的仍显示 Key。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { deviceApi, type DeviceQuery } from '@/api/devices'
import { productApi } from '@/api/products'
import type { ProductView } from '@/api/types'
import { useI18n } from 'vue-i18n'
import { createRequestSeq } from '@/utils/requestSeq'

const props = withDefaults(
  defineProps<{
    modelValue: string | string[] | null
    multiple?: boolean
    /** 多选时最多台数 */
    multipleLimit?: number
    /** 固定的产品筛选 */
    productKey?: string | null
    placeholder?: string
  }>(),
  { multiple: false, multipleLimit: 0, productKey: null, placeholder: undefined },
)
const emit = defineEmits<{ 'update:modelValue': [value: string | string[] | null] }>()

const { t } = useI18n()

/** 每次搜索取回的台数 */
const PAGE_SIZE = 20

const products = ref<ProductView[]>([])
/** 产品下拉的值（productKey 未固定时使用） */
const productFilter = ref('')
const keyword = ref('')
const loading = ref(false)
/** 本次搜索结果的设备 Key；标签在渲染时按当前语言取「名称（Key）」 */
const results = ref<string[]>([])
/** 已知设备名称（搜索结果与按 Key 补查），用来给已选设备显示名称 */
const names = ref(new Map<string, string>())
const seq = createRequestSeq()

const selected = computed<string[]>(() => {
  const v = props.modelValue
  return Array.isArray(v) ? v : v ? [v] : []
})

function label(key: string): string {
  const name = names.value.get(key)
  return name ? t('common.named', { name, identifier: key }) : key
}

/** 下拉选项：搜索结果 + 不在结果里的已选设备 */
const options = computed(() => {
  const keys = new Set(results.value)
  return [...results.value, ...selected.value.filter((k) => !keys.has(k))].map((k) => ({ value: k, label: label(k) }))
})

/** 按当前产品与关键字查一次设备列表（先发后到的旧响应丢弃） */
async function search(q = keyword.value): Promise<void> {
  keyword.value = q
  const id = seq.next()
  const product = props.productKey ?? productFilter.value
  const query: DeviceQuery = { page: 1, size: PAGE_SIZE, sort: 'name' }
  if (product) query.productKey = product
  if (q.trim()) query.keyword = q.trim()
  loading.value = true
  try {
    const page = await deviceApi.list(query)
    if (!seq.isLatest(id)) return
    for (const d of page.items) names.value.set(d.deviceKey, d.name)
    results.value = page.items.map((d) => d.deviceKey)
  } catch {
    if (seq.isLatest(id)) results.value = []
  } finally {
    if (seq.isLatest(id)) loading.value = false
  }
}

/** 给已选但还不知道名称的设备补查名称（查不到的保持显示 Key） */
async function resolveNames() {
  for (const key of selected.value) {
    if (names.value.has(key)) continue
    try {
      const d = await deviceApi.get(key)
      names.value.set(key, d.name)
    } catch {
      // 已删除或无权：显示 Key
    }
  }
}

function onChange(v: string | string[] | null) {
  emit('update:modelValue', props.multiple ? (Array.isArray(v) ? v : []) : (v || null) as string | null)
}

watch(() => props.productKey, () => void search())
watch(productFilter, () => void search())
watch(selected, () => void resolveNames())

onMounted(async () => {
  void resolveNames()
  if (!props.productKey) {
    try {
      products.value = (await productApi.list(1, 100)).items
    } catch {
      products.value = []
    }
  }
  await search('')
})

defineExpose({ options, search, productFilter })
</script>

<template>
  <div class="device-picker">
    <el-select v-if="!productKey" v-model="productFilter" class="product" clearable :placeholder="$t('dashboard.picker.allProducts')" data-test="device-product">
      <el-option v-for="p in products" :key="p.productKey" :label="p.name" :value="p.productKey" />
    </el-select>
    <el-select
      class="device"
      data-test="device-select"
      :model-value="modelValue ?? (multiple ? [] : '')"
      :multiple="multiple"
      :multiple-limit="multipleLimit"
      :allow-create="false"
      filterable
      remote
      :remote-method="search"
      :loading="loading"
      clearable
      :placeholder="placeholder ?? $t('dashboard.picker.searchDevice')"
      @update:model-value="onChange"
    >
      <el-option v-for="o in options" :key="o.value" :label="o.label" :value="o.value" />
    </el-select>
  </div>
</template>

<style scoped>
.device-picker {
  display: flex;
  gap: var(--cd-space-2);
  width: 100%;
}
.product {
  flex: 0 0 140px;
}
.device {
  flex: 1;
  min-width: 0;
}
</style>
