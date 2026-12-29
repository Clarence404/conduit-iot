<script setup lang="ts">
/**
 * 资产工作台概览卡（V0.6-A spec 3.3）：选中节点范围内的设备数、在线、停用（GET /device-stats），
 * 以及「活跃告警」（GET /alarms?state=ACTIVE&<范围>&size=1 的 total）——只在 showAlarms（有 alarm.read）时显示与请求。
 * 两个请求互不影响：任一失败只让对应的卡显示「—」；在线数在 Redis 不可用时为 null，同样显示「—」，从不显示成 0。
 * 范围变化时自动重新加载；refresh 供工作台每 30 秒刷新与调整归属后调用。先发后到的旧响应丢弃。
 */
import { ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { deviceStatsApi } from '@/api/deviceStats'
import { listAlarms } from '@/api/alarms'
import { problemCode, problemMessage } from '@/api/errors'
import type { DeviceStatsView } from '@/api/types'
import type { ScopeParams } from '@/utils/orgScope'
import { createRequestSeq } from '@/utils/requestSeq'

const props = defineProps<{ scope: ScopeParams; showAlarms: boolean }>()
const { t } = useI18n()

const stats = ref<DeviceStatsView | null>(null)
/** 设备统计取不到时的说明；null 为正常 */
const statsError = ref<string | null>(null)
const alarms = ref<number | null>(null)
const statsSeq = createRequestSeq()
const alarmSeq = createRequestSeq()

/** 数值文字：null / 未取到为「—」 */
function text(v: number | null | undefined): string {
  return v === null || v === undefined ? '—' : String(v)
}

/** 加载设备统计；失败时清空，卡片显示「—」 */
async function loadStats(): Promise<void> {
  const id = statsSeq.next()
  try {
    const v = await deviceStatsApi.get({ ...props.scope })
    if (!statsSeq.isLatest(id)) return
    stats.value = v
    statsError.value = null
  } catch (e) {
    if (!statsSeq.isLatest(id)) return
    stats.value = null
    // 设备太多时重试没有用，直接说明原因
    statsError.value = problemCode(e) === 'SCOPE_TOO_LARGE' ? problemMessage(e) : t('assets.overview.statsFailed')
  }
}

/** 加载活跃告警数（只要 total）；没有 alarm.read 时不请求，失败时显示「—」 */
async function loadAlarms(): Promise<void> {
  if (!props.showAlarms) return
  const id = alarmSeq.next()
  try {
    const page = await listAlarms({ state: 'ACTIVE', ...props.scope, size: 1 })
    if (alarmSeq.isLatest(id)) alarms.value = page.total
  } catch {
    if (alarmSeq.isLatest(id)) alarms.value = null
  }
}

/** 同时刷新全部卡片（各自失败互不影响） */
async function refresh(): Promise<void> {
  await Promise.all([loadStats(), loadAlarms()])
}

watch(
  () => JSON.stringify(props.scope),
  () => {
    stats.value = null
    alarms.value = null
    void refresh()
  },
  { immediate: true },
)

defineExpose({ refresh })
</script>

<template>
  <div class="node-overview">
    <div class="node-overview__card" data-test="card-total">
      <span class="node-overview__label">{{ $t('assets.overview.total') }}</span>
      <span class="node-overview__value">{{ text(stats?.total) }}</span>
      <span class="node-overview__foot">{{ $t('assets.overview.totalFoot') }}</span>
    </div>
    <div class="node-overview__card" data-test="card-online">
      <span class="node-overview__label">{{ $t('presence.online') }}</span>
      <span class="node-overview__value is-online">{{ text(stats?.online) }}</span>
      <span class="node-overview__foot">{{ $t('assets.overview.onlineFoot', { n: text(stats?.offline) }) }}</span>
    </div>
    <div class="node-overview__card" data-test="card-disabled">
      <span class="node-overview__label">{{ $t('assets.overview.disabled') }}</span>
      <span class="node-overview__value">{{ text(stats?.disabled) }}</span>
      <span class="node-overview__foot">{{ $t('assets.overview.retiredFoot', { n: text(stats?.retired) }) }}</span>
    </div>
    <div v-if="showAlarms" class="node-overview__card" data-test="card-alarms">
      <span class="node-overview__label">{{ $t('assets.overview.activeAlarms') }}</span>
      <span class="node-overview__value" :class="{ 'is-alarm': (alarms ?? 0) > 0 }">{{ text(alarms) }}</span>
      <span class="node-overview__foot">{{ $t('assets.overview.alarmsFoot') }}</span>
    </div>
    <p v-if="statsError" class="node-overview__failed">{{ statsError }}</p>
  </div>
</template>

<style scoped>
.node-overview {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(160px, 1fr));
  gap: var(--cd-space-3);
}

.node-overview__card {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-1);
  padding: var(--cd-space-3) var(--cd-space-4);
  background: var(--cd-panel-bg);
  border: 1px solid var(--cd-panel-border);
  border-radius: var(--cd-radius);
}

.node-overview__label,
.node-overview__foot {
  color: var(--el-text-color-secondary);
  font-size: var(--el-font-size-small);
}

.node-overview__value {
  color: var(--el-text-color-primary);
  font-size: 26px;
  font-weight: 600;
  line-height: 1.2;
}

.node-overview__value.is-online {
  color: var(--cd-online);
}

.node-overview__value.is-alarm {
  color: var(--el-color-danger);
}

.node-overview__failed {
  grid-column: 1 / -1;
  margin: 0;
  color: var(--el-color-danger);
  font-size: var(--el-font-size-small);
}
</style>
