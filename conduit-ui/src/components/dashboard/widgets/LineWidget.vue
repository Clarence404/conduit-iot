<script setup lang="ts">
/**
 * 折线组件 LINE（V0.6-A spec 5.3、5.5）：
 * - 按设备分组，每台设备一次历史查询（同设备的属性合并，≤ 8 个），时间范围取查看页生效的范围（预设在取数时以当前时刻为终点）；
 * - null 桶保留在序列里并断线（connectNulls: false），不插值、不补零；聚合模式取平均值，布尔按 1 / 0；
 * - 一张图多条线：最多两种单位，分别用左右两个 y 轴；物模型变化导致出现第三种单位时，多出的序列不画，角标提示；
 * - 查不到的设备（404）该设备的序列标「无权查看或已删除」，其他序列照画；其他错误整个组件「加载失败，重试」；
 * - 时间范围变化或手动刷新时重查；随看板刷新时每 max(refresh, 1m) 才重查，超过一天的范围每 5 分钟（历史查询比最新值贵）；
 * - 同一时刻只有一次查询：进行中的刷新轮次（含挂载后紧跟的首轮）跳过，进行中改了范围或序列则返回后补查一次。
 */
import { computed, onMounted, ref, watch } from 'vue'
import type { EChartsCoreOption } from 'echarts/core'
import { historyApi } from '@/api/history'
import { isAxiosError } from 'axios'
import type { DashboardTimeRange, LineConfig, LineSeries } from '@/api/dashboards'
import type { HistoryView, SeriesView } from '@/api/types'
import type { DashboardRound } from '@/composables/useDashboardData'
import { rangeToMs } from '@/utils/dashboardLayout'
import { refreshIntervalMs } from '@/utils/historyRange'
import { noAccess } from '@/utils/dashboardValue'
import { createRequestSeq } from '@/utils/requestSeq'
import WidgetCard from '../WidgetCard.vue'
import WidgetChart from '../WidgetChart.vue'

const props = defineProps<{
  title?: string
  config: LineConfig
  /** 查看页生效的时间范围（未解析） */
  range: DashboardTimeRange
  round: DashboardRound
  /** 看板刷新间隔毫秒；off 为 null */
  refreshMs: number | null
}>()

/** 两次随刷新重查之间至少间隔 1 分钟 */
const MIN_REFETCH_MS = 60_000

const loading = ref(true)
const failed = ref(false)
/** 设备 Key → 历史结果；查不到的设备为 'missing' */
const results = ref(new Map<string, HistoryView | 'missing'>())
const fetchedAt = ref<number | null>(null)
const seq = createRequestSeq()

/** 按设备分组的属性（保持首次出现的顺序） */
const groups = computed(() => {
  const m = new Map<string, string[]>()
  for (const s of props.config.series) {
    const list = m.get(s.deviceKey) ?? []
    if (!list.includes(s.property)) list.push(s.property)
    m.set(s.deviceKey, list)
  }
  return m
})

/** 进行中的一次查询；进行中不再发新的查询 */
let inflight: Promise<void> | null = null
/** 进行中时范围或序列变了：返回后按新条件补查一次 */
let rerun = false

/** 查一轮历史（进行中则并入它）：每台设备一次，404 记为该设备查不到 */
function fetch(): Promise<void> {
  if (!inflight) {
    inflight = query().finally(() => {
      inflight = null
      if (rerun) {
        rerun = false
        void fetch()
      }
    })
  }
  return inflight
}

/** 条件变化（时间范围、序列）：进行中的那次用的是旧条件，等它返回后再查 */
function refetch() {
  if (inflight) rerun = true
  else void fetch()
}

async function query() {
  const id = seq.next()
  const { from, to } = rangeToMs(props.range, Date.now())
  failed.value = false
  try {
    const entries = await Promise.all(
      [...groups.value].map(async ([deviceKey, properties]): Promise<[string, HistoryView | 'missing']> => {
        try {
          return [deviceKey, await historyApi.query(deviceKey, properties, from, to)]
        } catch (e) {
          if (isAxiosError(e) && e.response?.status === 404) return [deviceKey, 'missing']
          throw e
        }
      }),
    )
    if (!seq.isLatest(id)) return
    results.value = new Map(entries)
    fetchedAt.value = Date.now()
  } catch {
    if (seq.isLatest(id)) failed.value = true
  } finally {
    if (seq.isLatest(id)) loading.value = false
  }
}

/** 一条序列的显示名：配置的 label，否则「设备 Key · 属性名」 */
function seriesName(s: LineSeries, view: SeriesView | undefined): string {
  return s.label || `${s.deviceKey} · ${view?.name ?? s.property}`
}

/** 一个点的数值：聚合取平均（第 2 项），布尔按 1 / 0，其余非数值为 null（断线） */
function pointValue(p: (number | boolean | null)[]): number | null {
  const v = p[1]
  if (typeof v === 'boolean') return v ? 1 : 0
  return typeof v === 'number' ? v : null
}

/** 组装图表：单位分配到左右两个 y 轴，第三种单位起不画 */
const chart = computed(() => {
  const units: string[] = []
  const series: Record<string, unknown>[] = []
  const missing: string[] = []
  let unitOverflow = false
  for (const s of props.config.series) {
    const r = results.value.get(s.deviceKey)
    if (r === undefined) continue
    if (r === 'missing') {
      if (!missing.includes(s.deviceKey)) missing.push(s.deviceKey)
      continue
    }
    const view = r.series.find((x) => x.identifier === s.property)
    const unit = view?.unit ?? ''
    let axis = units.indexOf(unit)
    if (axis < 0) {
      if (units.length >= 2) {
        unitOverflow = true
        continue
      }
      units.push(unit)
      axis = units.length - 1
    }
    series.push({
      name: seriesName(s, view),
      type: 'line',
      yAxisIndex: axis,
      connectNulls: false,
      showSymbol: false,
      data: (view?.points ?? []).map((p) => [p[0] as number, pointValue(p)]),
    })
  }
  const { from, to } = rangeToMs(props.range, fetchedAt.value ?? Date.now())
  const option: EChartsCoreOption = {
    grid: { left: 48, right: units.length > 1 ? 48 : 16, top: 32, bottom: 24 },
    legend: { type: 'scroll', top: 0 },
    tooltip: { trigger: 'axis' },
    xAxis: { type: 'time', min: from, max: to },
    yAxis: (units.length ? units : ['']).map((u, i) => ({ type: 'value', scale: true, name: u, position: i === 0 ? 'left' : 'right' })),
    series,
  }
  return { option, missing, unitOverflow }
})

/** 刷新轮次：手动刷新总是重查，自动刷新满 max(refresh, 1m) 才重查，超过一天的范围满 5 分钟才重查；进行中（含挂载时那次）不再发 */
watch(
  () => props.round,
  (r) => {
    const { from, to } = rangeToMs(props.range, Date.now())
    const gap = Math.max(props.refreshMs ?? 0, MIN_REFETCH_MS, refreshIntervalMs(to - from))
    if (r.manual || fetchedAt.value === null || Date.now() - fetchedAt.value >= gap) void fetch()
  },
)
watch(() => JSON.stringify(props.range), refetch)
watch(() => JSON.stringify(props.config.series), refetch)

onMounted(() => void fetch())
</script>

<template>
  <WidgetCard :title="title" :time="fetchedAt" :loading="loading" :error="failed" @retry="fetch">
    <template #extra>
      <el-tag v-if="chart.unitOverflow" size="small" type="warning" data-test="unit-note" disable-transitions>{{ $t('dashboard.widget.unitOverflow') }}</el-tag>
    </template>
    <div class="line">
      <WidgetChart :option="chart.option" />
    </div>
    <div v-if="chart.missing.length" class="note" data-test="missing-note">{{ $t('dashboard.widget.missingNote', { keys: chart.missing.join($t('common.listSeparator')), reason: noAccess() }) }}</div>
  </WidgetCard>
</template>

<style scoped>
.line {
  flex: 1;
  min-height: 0;
  display: flex;
}
.note {
  font-size: 12px;
  color: var(--cd-text-muted);
}
</style>
