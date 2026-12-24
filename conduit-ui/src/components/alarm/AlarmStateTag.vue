<script setup lang="ts">
/**
 * 告警状态标签：活跃（红）、待确认（已恢复未确认，橙）、已关闭（灰）。
 * V0.6-B：已关闭且有手工关闭人（closedByName 非空）时，后面再加一个「手工关闭」标签（spec 3.5、3.7）。
 * 不看 recoverReason：从待确认手工关闭的告警恢复原因不是 MANUAL；重新打开会清空 closedByName 而 recoverReason 仍为 MANUAL。
 */
import { computed } from 'vue'
import type { AlarmState } from '@/api/alarms'

const props = defineProps<{ state: AlarmState; closedByName?: string | null }>()

const TYPES: Record<AlarmState, 'danger' | 'warning' | 'info'> = { ACTIVE: 'danger', UNACKED: 'warning', CLOSED: 'info' }
const type = computed(() => TYPES[props.state] ?? 'info')
/** 是否已知状态：未知值原样显示 */
const known = computed(() => props.state in TYPES)
const manual = computed(() => props.state === 'CLOSED' && props.closedByName != null)
</script>

<template>
  <span v-if="manual" class="state-tags">
    <el-tag :type="type" disable-transitions data-test="state-tag">{{ known ? $t(`alarm.state.${state}`) : state }}</el-tag>
    <el-tag type="info" effect="plain" size="small" disable-transitions data-test="manual-tag">{{ $t('alarm.manualClose') }}</el-tag>
  </span>
  <el-tag v-else :type="type" disable-transitions data-test="state-tag">{{ known ? $t(`alarm.state.${state}`) : state }}</el-tag>
</template>

<style scoped>
.state-tags {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-1);
}
</style>
