<script setup lang="ts">
/**
 * 计算字段的公式编辑（V0.5-C）：输入公式、点选可用测点插入、选一台设备用它最近一次上报的值试算。
 * 公式或设备变化后停顿 500 毫秒自动试算；公式有误时就地显示服务端给出的位置与原因。只显示最后一次试算的结果。
 */
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { deviceApi } from '@/api/devices'
import { thingModelApi } from '@/api/thingModel'
import { problemMessage } from '@/api/errors'
import type { FormulaPreview, PropertyView } from '@/api/types'
import { createRequestSeq } from '@/utils/requestSeq'

const props = defineProps<{
  productKey: string
  /** 正在编辑的属性标识，不能引用自己 */
  identifier: string
  properties: PropertyView[]
  decimals: string
  editing: boolean
}>()
const expression = defineModel<string>({ required: true })

const input = ref<{ textarea?: HTMLTextAreaElement } | null>(null)
const deviceKey = ref('')
const devices = ref<{ value: string; label: string }[]>([])
const loadingDevices = ref(false)
const preview = ref<FormulaPreview | null>(null)
const error = ref('')
const seq = createRequestSeq()
let timer: ReturnType<typeof setTimeout> | undefined

/** 可用测点：设备上报的、不是文本的 */
const usable = computed(() => props.properties.filter((p) => !p.expression && p.dataType !== 'TEXT' && p.identifier !== props.identifier))

/** 在光标处插入测点标识 */
function insert(identifier: string) {
  const el = input.value?.textarea
  const start = el?.selectionStart ?? expression.value.length
  const end = el?.selectionEnd ?? start
  expression.value = expression.value.slice(0, start) + identifier + expression.value.slice(end)
  el?.focus()
}

/** 按名称或 Key 找这个产品的设备 */
async function searchDevices(keyword: string) {
  loadingDevices.value = true
  try {
    const page = await deviceApi.list({ productKey: props.productKey, keyword: keyword || undefined, page: 1, size: 20 })
    devices.value = page.items.map((d) => ({ value: d.deviceKey, label: `${d.name} (${d.deviceKey})` }))
    if (!deviceKey.value && devices.value.length > 0) {
      deviceKey.value = devices.value[0].value
    }
  } catch {
    devices.value = []
  } finally {
    loadingDevices.value = false
  }
}

async function run() {
  const id = seq.next()
  const text = expression.value.trim()
  if (!text || !deviceKey.value) {
    preview.value = null
    error.value = ''
    return
  }
  const decimals = Number(props.decimals)
  try {
    const r = await thingModelApi.previewFormula(props.productKey, {
      expression: text,
      decimals: props.decimals.trim() && Number.isInteger(decimals) ? decimals : null,
      deviceKey: deviceKey.value,
    })
    if (!seq.isLatest(id)) return
    preview.value = r
    error.value = ''
  } catch (e) {
    if (!seq.isLatest(id)) return
    preview.value = null
    error.value = problemMessage(e)
  }
}

watch(
  () => [expression.value, deviceKey.value, props.decimals],
  () => {
    clearTimeout(timer)
    timer = setTimeout(() => void run(), 500)
  },
  { immediate: true },
)
void searchDevices('')
onBeforeUnmount(() => {
  clearTimeout(timer)
  seq.next()
})
</script>

<template>
  <el-form-item :label="$t('product.formula.label')" required>
    <el-input ref="input" v-model="expression" type="textarea" :rows="2" maxlength="500" :placeholder="$t('product.formula.placeholder')" data-test="formula" />
    <div v-if="error" class="error" data-test="formula-error">{{ error }}</div>
    <div class="cd-muted note">{{ usable.length ? $t('product.formula.insert') : $t('product.formula.noProperties') }}</div>
    <div class="chips">
      <el-button v-for="p in usable" :key="p.identifier" size="small" :title="p.name" @click="insert(p.identifier)">{{ p.identifier }}</el-button>
    </div>
    <div class="cd-muted note">{{ $t('product.formula.help') }}</div>
    <div v-if="editing" class="cd-muted note">{{ $t('product.formula.futureOnly') }}</div>
  </el-form-item>
  <el-form-item :label="$t('product.formula.device')">
    <el-select
      v-model="deviceKey"
      filterable
      remote
      :remote-method="searchDevices"
      :loading="loadingDevices"
      :placeholder="$t('product.formula.devicePlaceholder')"
      data-test="preview-device"
    >
      <el-option v-for="d in devices" :key="d.value" :label="d.label" :value="d.value" />
    </el-select>
    <div v-if="preview" class="result" data-test="preview">
      <span v-if="preview.ts === null" class="cd-muted">{{ $t('product.formula.neverReported') }}</span>
      <template v-else>
        <span class="cd-muted inputs">
          <span v-for="i in preview.inputs" :key="i.identifier">{{ i.identifier }} = {{ i.value ?? '—' }}</span>
        </span>
        <strong v-if="preview.value !== null">{{ $t('product.formula.result', { value: preview.value }) }}</strong>
        <span v-else class="warn">{{ $t('product.formula.noResult') }}</span>
      </template>
    </div>
  </el-form-item>
</template>

<style scoped>
.note {
  width: 100%;
  font-size: 12px;
  line-height: 1.6;
}
.chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--cd-space-1);
  max-height: 96px;
  overflow-y: auto;
}
.chips .el-button {
  margin-left: 0;
}
.error {
  width: 100%;
  color: var(--el-color-danger);
  font-size: 12px;
  line-height: 1.6;
}
.result {
  display: flex;
  flex-wrap: wrap;
  gap: var(--cd-space-3);
  width: 100%;
  line-height: 1.8;
}
.inputs {
  display: flex;
  flex-wrap: wrap;
  gap: var(--cd-space-2);
}
.warn {
  color: var(--el-color-warning);
}
</style>
