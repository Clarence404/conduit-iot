<script setup lang="ts">
/**
 * 「绑定子设备」对话框（V0.4-D spec 9）：列出本租户直连产品（非网关产品）下尚未绑定任何网关的设备（接口 access=DIRECT），
 * 可按产品与关键字筛选、翻页，多选（reserve-selection，跨页保留）后一次提交。
 * 容量：每台网关最多 200 台子设备，选中数超过剩余容量（200 - currentCount）时显示提示并禁用提交，不发请求。
 * 每次打开都清空选择（表格的 reserve-selection 另靠 clearSelection 清掉内部记录，对话框关闭后组件不销毁）。
 * 绑定成功后发出 bound 并关闭；失败显示服务端按当前语言给出的原因（需要补充说明的错误码见 utils/gateway）。
 */
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { deviceApi } from '@/api/devices'
import { gatewayApi } from '@/api/gateway'
import { productApi } from '@/api/products'
import { problemCode, problemMessage } from '@/api/errors'
import type { DeviceView, ProductView } from '@/api/types'
import { gatewayErrorText, MAX_SUB_DEVICES, remainingCapacity } from '@/utils/gateway'
import { PAGE_SIZES } from '@/utils/pagination'
import { useTable } from '@/composables/useTable'
import { t } from '@/i18n'

const props = defineProps<{ modelValue: boolean; gatewayKey: string; currentCount: number }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; bound: [] }>()

const products = ref<ProductView[]>([])
/** 筛选下拉只给直连产品：网关产品的设备不能作为子设备 */
const productOptions = computed(() => products.value.filter((p) => p.nodeType !== 'GATEWAY'))
const gatewayProductKeys = computed(() => new Set(products.value.filter((p) => p.nodeType === 'GATEWAY').map((p) => p.productKey)))
const productNames = computed(() => new Map(products.value.map((p) => [p.productKey, p.name])))

const filters = reactive({ productKey: '', keyword: '' })
const selected = ref<DeviceView[]>([])
const submitting = ref(false)
const tableRef = ref<{ clearSelection: () => void } | null>(null)

const { items, total, page, size, loading, failed, load, search, onSizeChange, onPageChange } = useTable<DeviceView>((p, s) =>
  deviceApi.list({
    productKey: filters.productKey || undefined,
    keyword: filters.keyword.trim() || undefined,
    access: 'DIRECT',
    page: p,
    size: s,
  }),
)

/** 当前页里排除网关产品下的设备（未选产品时列表可能带出网关设备自身） */
const rows = computed(() => items.value.filter((d) => !gatewayProductKeys.value.has(d.productKey)))

const remaining = computed(() => remainingCapacity(props.currentCount))
const overCapacity = computed(() => selected.value.length > remaining.value)
const canSubmit = computed(() => selected.value.length > 0 && !overCapacity.value && !submitting.value)

/** 打开时加载产品与第一页，并清空上次的选择与筛选 */
watch(
  () => props.modelValue,
  async (open) => {
    if (!open) return
    filters.productKey = ''
    filters.keyword = ''
    selected.value = []
    tableRef.value?.clearSelection()
    void search()
    try {
      products.value = (await productApi.list(1, 100)).items
    } catch (e) {
      ElMessage.error(problemMessage(e))
    }
  },
  { immediate: true },
)

function close() {
  emit('update:modelValue', false)
}

/** 提交绑定：超过剩余容量时不发请求；成功后通知父组件刷新并关闭 */
async function submit() {
  if (!canSubmit.value) return
  submitting.value = true
  try {
    const res = await gatewayApi.bind(props.gatewayKey, selected.value.map((d) => d.deviceKey))
    ElMessage.success(t('subDevices.bound', { n: res.bound }))
    emit('bound')
    close()
  } catch (e) {
    ElMessage.error(gatewayErrorText(problemCode(e)) ?? problemMessage(e))
  } finally {
    submitting.value = false
  }
}

defineExpose({ productOptions, filters, search })
</script>

<template>
  <el-dialog :model-value="modelValue" :title="$t('subDevices.bindTitle')" width="min(760px, 94vw)" :close-on-click-modal="false" @update:model-value="emit('update:modelValue', $event)">
    <el-form inline class="filters" @submit.prevent="search">
      <el-form-item :label="$t('subDevices.product')">
        <el-select v-model="filters.productKey" clearable :placeholder="$t('subDevices.allDirectProducts')" class="product-select" @change="search">
          <el-option v-for="p in productOptions" :key="p.productKey" :label="p.name" :value="p.productKey" />
        </el-select>
      </el-form-item>
      <el-form-item :label="$t('subDevices.keyword')">
        <el-input v-model="filters.keyword" :placeholder="$t('subDevices.keywordPlaceholder')" clearable @keyup.enter="search" />
      </el-form-item>
      <el-form-item>
        <el-button type="primary" @click="search">{{ $t('subDevices.query') }}</el-button>
      </el-form-item>
    </el-form>

    <el-table
      ref="tableRef"
      v-loading="loading"
      :data="rows"
      row-key="deviceKey"
      size="small"
      max-height="360"
      @selection-change="selected = $event"
    >
      <el-table-column type="selection" width="44" reserve-selection />
      <el-table-column :label="$t('common.name')" min-width="200">
        <template #default="{ row }">
          {{ row.name }}
          <div class="cd-muted">{{ row.deviceKey }}</div>
        </template>
      </el-table-column>
      <el-table-column :label="$t('subDevices.product')" min-width="150">
        <template #default="{ row }">{{ productNames.get(row.productKey) ?? row.productKey }}</template>
      </el-table-column>
      <template #empty>
        <el-empty v-if="failed" :description="$t('subDevices.loadFailed')" :image-size="48">
          <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
        </el-empty>
        <el-empty v-else :description="$t('subDevices.nothingToBind')" :image-size="48" />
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

    <p class="summary">
      {{ $t('subDevices.selection', { selected: selected.length, current: currentCount, remaining, max: MAX_SUB_DEVICES }) }}
    </p>
    <p v-if="overCapacity" data-test="capacity-warning" class="over">
      {{ $t('subDevices.overCapacity', { max: MAX_SUB_DEVICES, remaining }) }}
    </p>

    <template #footer>
      <el-button @click="close">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" :disabled="!canSubmit" :loading="submitting" @click="submit">{{ selected.length > 0 ? $t('subDevices.bindCount', { n: selected.length }) : $t('subDevices.bind') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.product-select {
  width: 200px;
}
.summary {
  margin: var(--cd-space-2) 0 0;
  color: var(--cd-text-muted);
  font-size: 13px;
}
.over {
  margin: var(--cd-space-1) 0 0;
  color: var(--el-color-danger);
  font-size: 13px;
}
</style>
