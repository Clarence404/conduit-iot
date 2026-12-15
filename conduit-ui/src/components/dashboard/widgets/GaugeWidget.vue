<script setup lang="ts">
/**
 * 仪表盘图组件 GAUGE（V0.6-A spec 5.3）：ECharts 仪表盘，量程 min～max；超出量程时指针停在端点，数字照实显示（数字在 DOM 中，不用图表 detail）。
 * 阈值按方向把量程分段着色（警告色 / 危险色）；未上报显示「—」且不画指针；查不到「无权查看或已删除」；失败「加载失败，重试」。
 */
import { computed } from 'vue'
import type { EChartsCoreOption } from 'echarts/core'
import type { GaugeConfig } from '@/api/dashboards'
import type { LatestEntry } from '@/composables/useDashboardData'
import { LEVEL_COLORS, NO_ACCESS, cssVar, findValue, isNumeric, numberText, thresholdLevel, unitOf } from '@/utils/dashboardValue'
import WidgetCard from '../WidgetCard.vue'
import WidgetChart from '../WidgetChart.vue'
import { useTheme } from '@/composables/useTheme'

const props = defineProps<{ title?: string; config: GaugeConfig; latest?: LatestEntry }>()
const emit = defineEmits<{ retry: [] }>()
const { isDark } = useTheme()

const v = computed(() => findValue(props.latest, props.config.property))
const value = computed(() => (isNumeric(v.value) ? v.value.value : null))
const decimals = computed(() => props.config.decimals ?? v.value?.decimals)
const level = computed(() => thresholdLevel(value.value, props.config.thresholds))
const name = computed(() => props.title || (typeof props.latest === 'object' ? `${props.latest.deviceName} · ${v.value?.name ?? props.config.property}` : props.config.property))

/** 量程分段颜色：[比例, 颜色]，按阈值方向切分 */
function axisColors(): [number, string][] {
  const { min, max, thresholds: t } = props.config
  const ratio = (x: number) => Math.min(1, Math.max(0, (x - min) / (max - min)))
  const base = 'rgba(128, 128, 128, 0.25)'
  if (!t) return [[1, base]]
  const warn = cssVar('--el-color-warning', '#e6a23c')
  const crit = cssVar('--el-color-danger', '#f56c6c')
  if (t.direction === 'ABOVE') {
    const stops: [number, string][] = []
    if (t.warning !== undefined && t.warning !== null) stops.push([ratio(t.warning), base])
    if (t.critical !== undefined && t.critical !== null) stops.push([ratio(t.critical), stops.length ? warn : base])
    stops.push([1, t.critical !== undefined && t.critical !== null ? crit : warn])
    return stops
  }
  const stops: [number, string][] = []
  if (t.critical !== undefined && t.critical !== null) stops.push([ratio(t.critical), crit])
  if (t.warning !== undefined && t.warning !== null) stops.push([ratio(t.warning), warn])
  stops.push([1, base])
  return stops
}

const option = computed<EChartsCoreOption>(() => {
  void isDark.value // 主题切换后重新读取 CSS 变量里的阈值颜色
  const { min, max } = props.config
  const pointer = value.value === null ? null : Math.min(max, Math.max(min, value.value))
  return {
    series: [
      {
        type: 'gauge',
        min,
        max,
        radius: '95%',
        center: ['50%', '60%'],
        startAngle: 210,
        endAngle: -30,
        axisLine: { lineStyle: { width: 10, color: axisColors() } },
        splitLine: { length: 8 },
        axisTick: { length: 4 },
        axisLabel: { distance: 14, fontSize: 10 },
        pointer: { show: pointer !== null, width: 4 },
        detail: { show: false },
        title: { show: false },
        data: pointer === null ? [] : [{ value: pointer }],
      },
    ],
  }
})
</script>

<template>
  <WidgetCard
    :title="name"
    :time="v?.ts ?? null"
    :loading="latest === undefined"
    :error="latest === 'error'"
    :message="latest === 'missing' ? NO_ACCESS : null"
    @retry="emit('retry')"
  >
    <div class="gauge">
      <WidgetChart :option="option" />
      <div class="readout">
        <span class="value" data-test="value" :data-level="level" :style="{ color: LEVEL_COLORS[level] }">{{ numberText(value, decimals) }}</span>
        <span v-if="value !== null && unitOf(v, config)" class="unit">{{ unitOf(v, config) }}</span>
      </div>
    </div>
  </WidgetCard>
</template>

<style scoped>
.gauge {
  flex: 1;
  min-height: 0;
  position: relative;
  display: flex;
  flex-direction: column;
}
.readout {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 4px;
  text-align: center;
}
.value {
  font-size: 22px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.unit {
  margin-left: var(--cd-space-1);
  font-size: 12px;
  color: var(--cd-text-muted);
}
</style>
