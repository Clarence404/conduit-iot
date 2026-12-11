<script setup lang="ts">
/** 告警级别标签：紧急（红）/ 重要（橙）/ 次要（灰蓝），颜色取 Element Plus 的 CSS 变量，深色主题下可读；告警中心、详情与规则管理共用。 */
import { computed } from 'vue'
import type { AlarmSeverity } from '@/api/alarms'

const props = defineProps<{ severity: AlarmSeverity }>()

const META: Record<AlarmSeverity, { label: string; type: 'danger' | 'warning' | 'info' }> = {
  CRITICAL: { label: '紧急', type: 'danger' },
  MAJOR: { label: '重要', type: 'warning' },
  MINOR: { label: '次要', type: 'info' },
}
const meta = computed(() => META[props.severity] ?? { label: props.severity, type: 'info' as const })
</script>

<template>
  <el-tag :type="meta.type" effect="dark" disable-transitions data-test="severity-tag">{{ meta.label }}</el-tag>
</template>
