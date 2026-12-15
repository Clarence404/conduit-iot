<script setup lang="ts">
/**
 * 按组件类型渲染一个仪表盘组件（V0.6-A spec 5.3）：查看页、编辑器、配置抽屉的预览与大屏共用，取数结果由 useDashboardData 提供。
 * VALUE / GAUGE / BAR / DEVICE_TABLE 读合并后的最新值；LINE、DEVICE_STATUS、ALARM_LIST 随 round 自己取数；TEXT 只做文本插值。
 */
import type { DashboardTimeRange, DashboardWidget } from '@/api/dashboards'
import type { DashboardRound, LatestEntry, TableEntry } from '@/composables/useDashboardData'
import ValueWidget from './widgets/ValueWidget.vue'
import GaugeWidget from './widgets/GaugeWidget.vue'
import LineWidget from './widgets/LineWidget.vue'
import BarWidget from './widgets/BarWidget.vue'
import DeviceStatusWidget from './widgets/DeviceStatusWidget.vue'
import DeviceTableWidget from './widgets/DeviceTableWidget.vue'
import AlarmListWidget from './widgets/AlarmListWidget.vue'
import TextWidget from './widgets/TextWidget.vue'

defineProps<{
  widget: DashboardWidget
  latest: Map<string, LatestEntry>
  tables: Map<string, TableEntry>
  round: DashboardRound
  /** 生效的时间范围（LINE） */
  range: DashboardTimeRange
  /** 看板刷新间隔毫秒，off 为 null（LINE 节流） */
  refreshMs: number | null
}>()
const emit = defineEmits<{ retry: [] }>()
</script>

<template>
  <ValueWidget v-if="widget.type === 'VALUE'" :title="widget.title" :config="widget.config" :latest="latest.get(widget.config.deviceKey)" @retry="emit('retry')" />
  <GaugeWidget v-else-if="widget.type === 'GAUGE'" :title="widget.title" :config="widget.config" :latest="latest.get(widget.config.deviceKey)" @retry="emit('retry')" />
  <LineWidget v-else-if="widget.type === 'LINE'" :title="widget.title" :config="widget.config" :range="range" :round="round" :refresh-ms="refreshMs" />
  <BarWidget v-else-if="widget.type === 'BAR'" :title="widget.title" :config="widget.config" :latest="latest" @retry="emit('retry')" />
  <DeviceStatusWidget v-else-if="widget.type === 'DEVICE_STATUS'" :title="widget.title" :config="widget.config" :round="round" />
  <DeviceTableWidget v-else-if="widget.type === 'DEVICE_TABLE'" :title="widget.title" :config="widget.config" :table="tables.get(widget.id)" :latest="latest" @retry="emit('retry')" />
  <AlarmListWidget v-else-if="widget.type === 'ALARM_LIST'" :title="widget.title" :config="widget.config" :round="round" />
  <TextWidget v-else-if="widget.type === 'TEXT'" :title="widget.title" :config="widget.config" />
</template>
