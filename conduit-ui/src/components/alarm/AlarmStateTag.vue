<script setup lang="ts">
/** 告警状态标签：活跃（红）、待确认（已恢复未确认，橙）、已关闭（灰）。 */
import { computed } from 'vue'
import type { AlarmState } from '@/api/alarms'

const props = defineProps<{ state: AlarmState }>()

const META: Record<AlarmState, { label: string; type: 'danger' | 'warning' | 'info' }> = {
  ACTIVE: { label: '活跃', type: 'danger' },
  UNACKED: { label: '待确认', type: 'warning' },
  CLOSED: { label: '已关闭', type: 'info' },
}
const meta = computed(() => META[props.state] ?? { label: props.state, type: 'info' as const })
</script>

<template>
  <el-tag :type="meta.type" disable-transitions data-test="state-tag">{{ meta.label }}</el-tag>
</template>
