<script setup lang="ts">
/**
 * 柱状图组件 BAR（V0.6-A spec 5.3、5.5）：同一属性在多台设备上的最新值，横轴为设备名。
 * 无样本的设备是空柱（数据 null），横轴标签追加「（—）」（括号样式按当前语言），不画 0；排序 DESC / ASC 时无样本排在最后；
 * 查不到的设备不画柱，在下方标「无权查看或已删除」；任一设备所在请求失败时整个组件「加载失败，重试」。
 */
import { computed } from 'vue'
import type { EChartsCoreOption } from 'echarts/core'
import type { BarConfig } from '@/api/dashboards'
import type { LatestEntry } from '@/composables/useDashboardData'
import { DASH, noAccess, findValue, isNumeric, numberText, unitOf } from '@/utils/dashboardValue'
import WidgetCard from '../WidgetCard.vue'
import WidgetChart from '../WidgetChart.vue'
import { useI18n } from 'vue-i18n'

const props = defineProps<{ title?: string; config: BarConfig; latest: Map<string, LatestEntry> }>()
const emit = defineEmits<{ retry: [] }>()
const { t } = useI18n()

const entries = computed(() => props.config.deviceKeys.map((k) => ({ key: k, entry: props.latest.get(k) })))
const loading = computed(() => entries.value.some((e) => e.entry === undefined))
const failed = computed(() => entries.value.some((e) => e.entry === 'error'))
const missing = computed(() => entries.value.filter((e) => e.entry === 'missing').map((e) => e.key))

/** 可画的柱：设备名、值（null = 无样本）、单位、小数位、采样时间 */
const bars = computed(() => {
  const list = entries.value.flatMap(({ key, entry }) => {
    if (typeof entry !== 'object') return []
    const v = findValue(entry, props.config.property)
    return [{ name: entry.deviceName || key, value: isNumeric(v) ? v.value : null, unit: unitOf(v, props.config), decimals: props.config.decimals ?? v?.decimals, ts: v?.ts ?? null }]
  })
  if (props.config.sort === 'NONE') return list
  const dir = props.config.sort === 'DESC' ? -1 : 1
  return [...list].sort((a, b) => {
    if (a.value === null || b.value === null) return a.value === null ? (b.value === null ? 0 : 1) : -1
    return dir * (a.value - b.value)
  })
})

/** 最近的采样时间 */
const time = computed(() => bars.value.reduce<number | null>((m, b) => (b.ts !== null && (m === null || b.ts > m) ? b.ts : m), null))

const option = computed<EChartsCoreOption>(() => {
  const unit = bars.value.find((b) => b.unit)?.unit ?? ''
  return {
    grid: { left: 48, right: 16, top: 24, bottom: 40 },
    tooltip: { trigger: 'axis' },
    xAxis: { type: 'category', data: bars.value.map((b) => (b.value === null ? t('common.named', { name: b.name, identifier: DASH }) : b.name)), axisLabel: { interval: 0, hideOverlap: true } },
    yAxis: { type: 'value', name: unit },
    series: [
      {
        type: 'bar',
        barMaxWidth: 36,
        label: { show: true, position: 'top', formatter: (p: { dataIndex: number }) => numberText(bars.value[p.dataIndex]?.value ?? null, bars.value[p.dataIndex]?.decimals) },
        data: bars.value.map((b) => b.value),
      },
    ],
  }
})
</script>

<template>
  <WidgetCard :title="title" :time="time" :loading="loading" :error="failed" @retry="emit('retry')">
    <div class="bar">
      <WidgetChart :option="option" />
    </div>
    <div v-if="missing.length" class="note" data-test="missing-note">{{ $t('dashboard.widget.missingNote', { keys: missing.join($t('common.listSeparator')), reason: noAccess() }) }}</div>
  </WidgetCard>
</template>

<style scoped>
.bar {
  flex: 1;
  min-height: 0;
  display: flex;
}
.note {
  font-size: 12px;
  color: var(--cd-text-muted);
}
</style>
