<script setup lang="ts">
/** 告警状态标签：活跃（红）、待确认（已恢复未确认，橙）、已关闭（灰）。是不是手工关闭另占一列，不叠在这里。 */
import { computed } from 'vue'
import type { AlarmState } from '@/api/alarms'

const props = defineProps<{ state: AlarmState }>()

const TYPES: Record<AlarmState, 'danger' | 'warning' | 'info'> = { ACTIVE: 'danger', UNACKED: 'warning', CLOSED: 'info' }
const type = computed(() => TYPES[props.state] ?? 'info')
/** 是否已知状态：未知值原样显示 */
const known = computed(() => props.state in TYPES)
</script>

<template>
  <el-tag :type="type" disable-transitions data-test="state-tag">{{ known ? $t(`alarm.state.${state}`) : state }}</el-tag>
</template>
