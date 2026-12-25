<script setup lang="ts">
/**
 * 转发记录抽屉（V0.7-B 第二批）：顶部为近 30 天每小时送达与失败条数，下面逐批列出时间、数据时间段、条数、结果与原因、次数、耗时；
 * 按结果筛选，每页 20 条；展开一行看这批数据（打开时才取，只显示前 100 条）。失败且数据还在的可以重新发送，停用的不能重发。
 * 有待发送的批次且抽屉打开时每 5 秒刷新列表。
 */
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import type { EChartsCoreOption } from 'echarts/core'
import { ElMessage } from 'element-plus'
import { dataForwardApi, type DataForward, type ForwardBatch, type ForwardHour } from '@/api/dataForwards'
import { problemMessage } from '@/api/errors'
import type { DeliveryStatus } from '@/api/webhooks'
import WidgetChart from '@/components/dashboard/WidgetChart.vue'
import { createVisiblePoller } from '@/composables/usePolling'
import { useTable } from '@/composables/useTable'
import { t } from '@/i18n'
import { formatDateTime } from '@/utils/format'
import { PAGE_SIZES } from '@/utils/pagination'
import { forwardErrorText } from '@/utils/push'

const props = defineProps<{ modelValue: boolean; forward: DataForward | null }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; changed: [] }>()

const STATUS: DeliveryStatus[] = ['PENDING', 'SENT', 'FAILED', 'ABANDONED']
const TAG = { PENDING: 'warning', SENT: 'success', FAILED: 'danger', ABANDONED: 'info' } as const
/** 展开时最多显示的数据条数 */
const SHOWN = 100
const status = ref<DeliveryStatus | ''>('')
const errorText = ref('')
const hours = ref<ForwardHour[]>([])
/** 已取回的数据：批次 id → 格式化后的正文 */
const bodies = reactive<Record<number, string>>({})
const working = ref(false)

const { items, total, page, size, loading, failed, load, search, onSizeChange, onPageChange } = useTable<ForwardBatch>(
  (p, s) =>
    props.forward
      ? dataForwardApi.batches(props.forward.id, { ...(status.value ? { status: status.value } : {}), page: p, size: s })
      : Promise.resolve({ items: [], total: 0, page: 1, size: s }),
  { errorMessage: (e) => (errorText.value = problemMessage(e)) },
)
const title = computed(() => t('forward.batches.title', { name: props.forward?.name ?? '' }))

const option = computed<EChartsCoreOption>(() => {
  const series = (key: 'sent' | 'failed', color: string) => ({
    name: t(`forward.batches.${key}`),
    type: 'bar',
    stack: 'records',
    // 数据少时一根柱子会占满整幅图
    barMaxWidth: 12,
    itemStyle: { color },
    data: hours.value.map((h) => [h.hour, h[key]]),
  })
  return {
    grid: { left: 56, right: 16, top: 28, bottom: 24 },
    tooltip: { trigger: 'axis' },
    legend: { top: 0, right: 0 },
    // 至少画出最近一天，避免刚开始转发时横轴挤成一点
    xAxis: { type: 'time', min: (v: { min: number }) => Math.min(v.min, Date.now() - 86_400_000), max: () => Date.now() },
    yAxis: { type: 'value', minInterval: 1 },
    series: [series('sent', '#67c23a'), series('failed', '#f56c6c')],
  }
})

async function loadStats(): Promise<void> {
  if (!props.forward) return
  const id = props.forward.id
  try {
    const list = await dataForwardApi.stats(id)
    if (props.forward?.id === id) hours.value = list
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

const poller = createVisiblePoller(async () => {
  if (props.modelValue && items.value.some((b) => b.status === 'PENDING')) await load()
}, 5000)

watch(
  // 分别监听：父页面定时刷新会换成新对象，id 不变时不得重置筛选与页码
  [() => props.modelValue, () => props.forward?.id],
  ([open]) => {
    poller.stop()
    if (!open) return
    status.value = ''
    size.value = 20
    hours.value = []
    Object.keys(bodies).forEach((k) => delete bodies[Number(k)])
    void loadStats()
    void search()
    poller.start()
  },
  { immediate: true },
)
onBeforeUnmount(() => poller.dispose())

function refresh(): void {
  void loadStats()
  void load()
}

/** 展开时取这批数据 */
async function expand(row: ForwardBatch): Promise<void> {
  if (!props.forward || bodies[row.id]) return
  if (!row.available) {
    bodies[row.id] = t('forward.batches.noData')
    return
  }
  try {
    const { records } = await dataForwardApi.batch(props.forward.id, row.id)
    if (!records) bodies[row.id] = t('forward.batches.noData')
    else {
      const note = records.length > SHOWN ? `${t('forward.batches.first', { n: records.length, max: SHOWN })}\n` : ''
      bodies[row.id] = note + JSON.stringify(records.slice(0, SHOWN), null, 2)
    }
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/** 重新发送一批，或（不给行时）全部失败的 */
async function resend(row?: ForwardBatch): Promise<void> {
  if (!props.forward) return
  working.value = true
  try {
    let n = 1
    if (row) await dataForwardApi.resend(props.forward.id, row.id)
    else n = (await dataForwardApi.resendFailed(props.forward.id)).count
    ElMessage.success(t('forward.batches.resent', { n }))
    await load()
    emit('changed')
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    working.value = false
  }
}

/** 下次尝试时间：只在重试排期中显示；异常时不按单批排期（见列表的下次试探） */
function nextAttempt(row: ForwardBatch): string | null {
  if (!row.nextAttemptAt || !row.attempts || props.forward?.health === 'ABNORMAL') return null
  return Date.parse(row.nextAttemptAt) > Date.now() ? row.nextAttemptAt : null
}
</script>

<template>
  <el-drawer :model-value="modelValue" :title="title" size="1000px" @update:model-value="(v: boolean) => emit('update:modelValue', v)">
    <div v-if="hours.length" data-test="forward-chart">
      <div class="cd-muted small">{{ $t('forward.batches.chart') }}</div>
      <div class="chart"><WidgetChart :option="option" /></div>
    </div>
    <div class="toolbar">
      <el-select v-model="status" clearable :placeholder="$t('push.deliveries.allStatus')" class="status" @change="search">
        <el-option v-for="s in STATUS" :key="s" :value="s" :label="$t(`push.deliveryStatus.${s}`)" />
      </el-select>
      <el-button :loading="loading" @click="refresh">{{ $t('common.refresh') }}</el-button>
      <el-button v-if="forward?.enabled" data-test="forward-resend-failed" :loading="working" @click="resend()">{{ $t('push.deliveries.resendFailed') }}</el-button>
      <span class="cd-muted small keep">{{ $t('forward.batches.keep') }}</span>
    </div>
    <el-table v-loading="loading" :data="items" row-key="id" @expand-change="expand">
      <el-table-column type="expand">
        <template #default="{ row }"><pre class="body" data-test="batch-body">{{ bodies[row.id] ?? '…' }}</pre></template>
      </el-table-column>
      <el-table-column :label="$t('forward.batches.time')" width="165">
        <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column :label="$t('forward.batches.span')" min-width="170">
        <template #default="{ row }">
          {{ formatDateTime(row.firstTs) }}
          <div v-if="row.lastTs !== row.firstTs" class="cd-muted small">~ {{ formatDateTime(row.lastTs) }}</div>
        </template>
      </el-table-column>
      <el-table-column :label="$t('forward.batches.records')" prop="records" width="80" />
      <el-table-column :label="$t('push.deliveries.result')" min-width="190">
        <template #default="{ row }">
          <el-tag :type="TAG[row.status as DeliveryStatus]" size="small" disable-transitions>{{ $t(`push.deliveryStatus.${row.status as DeliveryStatus}`) }}</el-tag>
          <span v-if="row.status === 'FAILED' && !row.available" class="cd-muted small cleaned">{{ $t('forward.batches.cleaned') }}</span>
          <div v-if="row.error" class="cd-muted small">{{ forwardErrorText(row.error, row.httpStatus) }}</div>
          <div v-if="nextAttempt(row)" class="cd-muted small">{{ $t('push.deliveries.next', { time: formatDateTime(nextAttempt(row)!) }) }}</div>
        </template>
      </el-table-column>
      <el-table-column :label="$t('push.deliveries.attempts')" prop="attempts" width="80" />
      <el-table-column :label="$t('push.deliveries.duration')" width="90">
        <template #default="{ row }">{{ row.durationMs === null ? '—' : `${row.durationMs} ms` }}</template>
      </el-table-column>
      <el-table-column :label="$t('common.actions')" width="100" fixed="right">
        <template #default="{ row }">
          <el-button v-if="forward?.enabled && row.status === 'FAILED' && row.available" data-test="forward-resend" link type="primary" :disabled="working" @click="resend(row)">
            {{ $t('push.deliveries.resend') }}
          </el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty v-if="failed" :description="errorText"><el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button></el-empty>
        <el-empty v-else :description="$t('forward.batches.empty')" />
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
  </el-drawer>
</template>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
  margin-bottom: var(--cd-space-3);
}
.toolbar .el-button {
  margin-left: 0;
}
.status {
  width: 160px;
  flex-shrink: 0;
}
.small {
  font-size: 12px;
  line-height: 1.5;
}
.cleaned {
  margin-left: var(--cd-space-2);
}
.chart {
  height: 160px;
  margin-bottom: var(--cd-space-3);
}
.body {
  margin: 0;
  padding: var(--cd-space-2) var(--cd-space-4);
  max-height: 400px;
  overflow: auto;
  background: var(--el-fill-color-light);
}
</style>
