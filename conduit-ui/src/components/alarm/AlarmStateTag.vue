<script setup lang="ts">
/**
 * 告警状态标签：活跃（红）、待确认（已恢复未确认，橙）、已关闭（灰）。
 * V0.6-B：已关闭且有手工关闭人（closedByName 非空）时，后面再加一个「手工关闭」标签（spec 3.5、3.7）。
 * 不看 recoverReason：从待确认手工关闭的告警恢复原因不是 MANUAL；重新打开会清空 closedByName 而 recoverReason 仍为 MANUAL。
 */
import { computed } from 'vue'
import type { AlarmState } from '@/api/alarms'

const props = defineProps<{ state: AlarmState; closedByName?: string | null }>()

const META: Record<AlarmState, { label: string; type: 'danger' | 'warning' | 'info' }> = {
  ACTIVE: { label: '活跃', type: 'danger' },
  UNACKED: { label: '待确认', type: 'warning' },
  CLOSED: { label: '已关闭', type: 'info' },
}
const meta = computed(() => META[props.state] ?? { label: props.state, type: 'info' as const })
const manual = computed(() => props.state === 'CLOSED' && props.closedByName != null)
</script>

<template>
  <span v-if="manual" class="state-tags">
    <el-tag :type="meta.type" disable-transitions data-test="state-tag">{{ meta.label }}</el-tag>
    <el-tag type="info" effect="plain" size="small" disable-transitions data-test="manual-tag">手工关闭</el-tag>
  </span>
  <el-tag v-else :type="meta.type" disable-transitions data-test="state-tag">{{ meta.label }}</el-tag>
</template>

<style scoped>
.state-tags {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-1);
}
</style>
