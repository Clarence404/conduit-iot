<script setup lang="ts">
/** 告警级别标签：紧急（红）/ 重要（橙）/ 次要（灰蓝），颜色取 Element Plus 的 CSS 变量，深色主题下可读；告警中心、详情与规则管理共用。 */
import { computed } from 'vue'
import type { AlarmSeverity } from '@/api/alarms'

const props = defineProps<{ severity: AlarmSeverity }>()

const TYPES: Record<AlarmSeverity, 'danger' | 'warning' | 'info'> = { CRITICAL: 'danger', MAJOR: 'warning', MINOR: 'info' }
const type = computed(() => TYPES[props.severity] ?? 'info')
/** 是否已知级别：未知值原样显示 */
const known = computed(() => props.severity in TYPES)
</script>

<template>
  <el-tag :type="type" effect="dark" disable-transitions data-test="severity-tag">{{ known ? $t(`alarm.severity.${severity}`) : severity }}</el-tag>
</template>
