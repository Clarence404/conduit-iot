<script setup lang="ts">
/**
 * 单设备历史导出对话框（V0.6-B spec 4.4、4.5，设备详情「历史」标签「导出」打开）：选粒度（原始 / 1 分钟 / 5 分钟 / 15 分钟 / 1 小时 / 1 天）、
 * 测点（1～8 个）与时间范围，打开时默认取当前曲线的测点与时间范围。
 * 聚合粒度按与服务端同一公式（from 向下对齐到桶后的跨度 ÷ 桶宽，向上取整）预估行数，超过 20 万行禁用「确定」并提示；
 * 原始粒度无法预估，超限由服务端 400 EXPORT_TOO_LARGE 提示。选 1 天时注明按 UTC 日对齐（桶原点 1970，与曲线聚合一致）。
 * 确定后经 axios 以 Blob 下载并保存，成功即关闭；失败提示中文错误、对话框保留。导出中按钮显示「导出中…」并禁用。
 */
import { computed, ref, watch } from 'vue'
import {
  estimateHistoryRows,
  exportHistory,
  formatRows,
  HISTORY_BUCKETS,
  HISTORY_EXPORT_MAX_ROWS,
  type HistoryBucket,
} from '@/api/exports'
import { useExport } from '@/composables/useExport'
import { rangeError, type TimeRange } from '@/utils/historyRange'
import { MAX_SELECTED, type PropertyCandidate } from '@/utils/historyProperties'

const props = defineProps<{
  modelValue: boolean
  deviceKey: string
  /** 可选测点（与曲线的测点下拉相同，不含文本测点） */
  candidates: PropertyCandidate[]
  /** 打开时默认选中的测点（当前曲线） */
  initialProperties: string[]
  /** 打开时默认的时间范围（当前曲线） */
  initialRange: TimeRange
}>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean] }>()

const bucket = ref<HistoryBucket>('raw')
const selected = ref<string[]>([])
const range = ref<[Date, Date] | null>(null)
const { exporting, run } = useExport()

/** 按打开时的曲线状态重置表单 */
function resetForm() {
  bucket.value = 'raw'
  selected.value = props.initialProperties.slice(0, MAX_SELECTED)
  range.value = [new Date(props.initialRange.from), new Date(props.initialRange.to)]
}

watch(
  () => props.modelValue,
  (open) => {
    if (open) resetForm()
  },
  { immediate: true },
)

/** 当前选择的时间范围（毫秒）；未选为 null */
const span = computed<TimeRange | null>(() =>
  range.value ? { from: range.value[0].getTime(), to: range.value[1].getTime() } : null,
)
/** 时间范围不合法的提示（跨度 1 分钟～30 天） */
const spanError = computed(() => (span.value ? rangeError(span.value) : '请选择时间范围'))
/** 聚合的预估行数；原始粒度或范围不合法时为 null */
const estimate = computed(() =>
  span.value && !spanError.value ? estimateHistoryRows(span.value.from, span.value.to, bucket.value) : null,
)
const overLimit = computed(() => estimate.value !== null && estimate.value > HISTORY_EXPORT_MAX_ROWS)
const canSubmit = computed(() => selected.value.length > 0 && !spanError.value && !overLimit.value)

/** 行数说明：原始不预估，聚合给出预估行数，超限时说明上限 */
const estimateText = computed(() => {
  if (bucket.value === 'raw') return `原始粒度无法预估行数，超过 ${formatRows(HISTORY_EXPORT_MAX_ROWS)} 行时会提示改用聚合`
  if (estimate.value === null) return ''
  if (overLimit.value) {
    return `预计 ${formatRows(estimate.value)} 行，超过上限 ${formatRows(HISTORY_EXPORT_MAX_ROWS)} 行，请缩小范围或选更大的粒度`
  }
  return `预计 ${formatRows(estimate.value)} 行（无数据的时段照常输出空行）`
})

/** 导出并保存；成功后关闭 */
async function submit() {
  if (!canSubmit.value || !span.value) return
  const params = { deviceKey: props.deviceKey, properties: [...selected.value], from: span.value.from, to: span.value.to, bucket: bucket.value }
  if (await run(() => exportHistory(params))) emit('update:modelValue', false)
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="导出历史数据"
    width="min(560px, 92vw)"
    class="history-export-dialog"
    :close-on-click-modal="false"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <el-form label-width="80px" @submit.prevent>
      <el-form-item label="粒度">
        <el-radio-group v-model="bucket" size="small">
          <el-radio-button v-for="b in HISTORY_BUCKETS" :key="b.value" :value="b.value" :data-test="`bucket-${b.value}`">
            {{ b.label }}
          </el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="测点">
        <el-select
          v-model="selected"
          multiple
          collapse-tags
          collapse-tags-tooltip
          :multiple-limit="MAX_SELECTED"
          placeholder="选择测点（最多 8 个）"
          class="field"
        >
          <el-option v-for="c in candidates" :key="c.identifier" :label="c.label" :value="c.identifier" />
        </el-select>
      </el-form-item>
      <el-form-item label="时间范围">
        <el-date-picker
          v-model="range"
          type="datetimerange"
          range-separator="至"
          start-placeholder="开始时间"
          end-placeholder="结束时间"
          class="field"
        />
      </el-form-item>
    </el-form>
    <div class="notes">
      <div v-if="spanError" class="error" data-test="span-error">{{ spanError }}</div>
      <div v-else :class="['estimate', { error: overLimit }]" data-test="estimate">{{ estimateText }}</div>
      <div v-if="bucket === '1d'" class="hint" data-test="utc-note">按 UTC 日对齐：每个桶从 UTC 0 点开始（与曲线聚合一致），不是本地日</div>
      <div v-if="bucket !== 'raw'" class="hint">数值测点输出平均、最小、最大三列，布尔与枚举输出桶内最后值。</div>
    </div>
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">取消</el-button>
      <el-button
        type="primary"
        data-test="history-export-submit"
        :disabled="!canSubmit || exporting"
        :loading="exporting"
        @click="submit"
      >
        {{ exporting ? '导出中…' : '确定' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.field {
  width: 100%;
}
.notes {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-1);
  font-size: 13px;
}
.estimate {
  color: var(--el-text-color-regular);
}
.hint {
  color: var(--cd-text-muted);
}
.error {
  color: var(--el-color-danger);
}
</style>
