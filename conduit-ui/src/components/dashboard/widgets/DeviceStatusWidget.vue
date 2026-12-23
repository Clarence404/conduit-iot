<script setup lang="ts">
/**
 * 设备状态组件 DEVICE_STATUS（V0.6-A spec 4.2、5.3、5.5）：范围内在线 / 离线 / 停用三格数字 + 小环形图，退役不计。
 * Redis 不可用时在线、离线为「—」（环形图只画停用）；范围不存在或无权（400 ORGANIZATION_NOT_FOUND）显示「范围不存在或无权查看」；
 * 其他失败「加载失败，重试」（不显示 0）。每轮看板刷新重查一次，上一次未返回时跳过。
 */
import { computed, onMounted, ref, watch } from 'vue'
import type { EChartsCoreOption } from 'echarts/core'
import { deviceStatsApi } from '@/api/deviceStats'
import { problemCode } from '@/api/errors'
import type { DeviceStatusConfig } from '@/api/dashboards'
import type { DeviceStatsView } from '@/api/types'
import type { DashboardRound } from '@/composables/useDashboardData'
import { scopeParams } from '@/utils/orgScope'
import { formatCount } from '@/utils/format'
import { scopeNotFound, cssVar } from '@/utils/dashboardValue'
import { useTheme } from '@/composables/useTheme'
import WidgetCard from '../WidgetCard.vue'
import WidgetChart from '../WidgetChart.vue'
import { useI18n } from 'vue-i18n'

const props = defineProps<{ title?: string; config: DeviceStatusConfig; round: DashboardRound }>()

const { t } = useI18n()
const { isDark } = useTheme()
const stats = ref<DeviceStatsView | null>(null)
const loading = ref(true)
const failed = ref(false)
const scopeMissing = ref(false)
const fetchedAt = ref<number | null>(null)
let busy = false

/** 取一次统计；上一次未返回时不重复发 */
async function fetch() {
  if (busy) return
  busy = true
  try {
    stats.value = await deviceStatsApi.get(scopeParams(props.config.scope))
    failed.value = false
    scopeMissing.value = false
    fetchedAt.value = Date.now()
  } catch (e) {
    stats.value = null
    scopeMissing.value = problemCode(e) === 'ORGANIZATION_NOT_FOUND'
    failed.value = !scopeMissing.value
  } finally {
    busy = false
    loading.value = false
  }
}

const option = computed<EChartsCoreOption>(() => {
  void isDark.value
  const s = stats.value
  const data = [
    { name: t('presence.online'), value: s?.online ?? null, color: cssVar('--el-color-success', '#67c23a') },
    { name: t('presence.offline'), value: s?.offline ?? null, color: cssVar('--el-text-color-placeholder', '#a8abb2') },
    { name: t('dashboard.widget.disabled'), value: s?.disabled ?? null, color: cssVar('--el-color-warning', '#e6a23c') },
  ].filter((d): d is { name: string; value: number; color: string } => d.value !== null)
  return {
    tooltip: { trigger: 'item' },
    series: [
      {
        type: 'pie',
        radius: ['55%', '80%'],
        label: { show: false },
        data: data.map((d) => ({ name: d.name, value: d.value, itemStyle: { color: d.color } })),
      },
    ],
  }
})

watch(() => props.round, () => void fetch())
watch(() => JSON.stringify(props.config.scope), () => void fetch())
onMounted(() => void fetch())
</script>

<template>
  <WidgetCard
    :title="title"
    :time="fetchedAt"
    :loading="loading"
    :error="failed"
    :message="scopeMissing ? scopeNotFound() : null"
    @retry="fetch"
  >
    <div v-if="stats" class="status">
      <div class="ring"><WidgetChart :option="option" /></div>
      <div class="cells">
        <div class="cell" data-test="online"><span class="num online">{{ formatCount(stats.online) }}</span><span class="label">{{ $t('presence.online') }}</span></div>
        <div class="cell" data-test="offline"><span class="num">{{ formatCount(stats.offline) }}</span><span class="label">{{ $t('presence.offline') }}</span></div>
        <div class="cell" data-test="disabled"><span class="num disabled">{{ formatCount(stats.disabled) }}</span><span class="label">{{ $t('dashboard.widget.disabled') }}</span></div>
      </div>
    </div>
  </WidgetCard>
</template>

<style scoped>
.status {
  flex: 1;
  min-height: 0;
  display: flex;
  align-items: center;
  gap: var(--cd-space-3);
}
.ring {
  flex: 0 0 40%;
  height: 100%;
  min-height: 0;
  display: flex;
}
.cells {
  flex: 1;
  display: flex;
  justify-content: space-around;
}
.cell {
  display: flex;
  flex-direction: column;
  align-items: center;
}
.num {
  font-size: 24px;
  font-weight: 600;
  color: var(--el-text-color-primary);
  font-variant-numeric: tabular-nums;
}
.num.online {
  color: var(--cd-online);
}
.num.disabled {
  color: var(--el-color-warning);
}
.label {
  font-size: 12px;
  color: var(--cd-text-muted);
}
</style>
