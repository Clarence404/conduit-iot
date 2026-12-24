<script setup lang="ts">
/**
 * 告警列表组件 ALARM_LIST（V0.6-A spec 4.3、5.3、5.5）：范围内活跃告警（state=ACTIVE），按开启时间倒序取前 limit 条，
 * 列为级别、设备、规则、开启时间，点行进入告警详情。severities 缺省或空 = 全部级别（一次请求）；选了部分级别时按级别分别请求
 * （接口只收单个级别）后合并排序。没有 alarm.read 时显示「无权查看告警」且不请求；范围不存在「范围不存在或无权查看」；
 * 其他失败「加载失败，重试」。每轮看板刷新重查一次，上一次未返回时跳过。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { listAlarms, type AlarmView } from '@/api/alarms'
import { problemCode } from '@/api/errors'
import type { AlarmListConfig } from '@/api/dashboards'
import type { DashboardRound } from '@/composables/useDashboardData'
import { useAuthStore } from '@/stores/auth'
import { canReadAlarm } from '@/utils/permissions'
import { scopeParams } from '@/utils/orgScope'
import { scopeNotFound } from '@/utils/dashboardValue'
import WidgetCard from '../WidgetCard.vue'
import AlarmSeverityTag from '@/components/alarm/AlarmSeverityTag.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import { useI18n } from 'vue-i18n'

const props = defineProps<{ title?: string; config: AlarmListConfig; round: DashboardRound }>()

const { t } = useI18n()
const router = useRouter()
const auth = useAuthStore()
const allowed = computed(() => canReadAlarm(auth.user))
const alarms = ref<AlarmView[]>([])
const loading = ref(true)
const failed = ref(false)
const scopeMissing = ref(false)
const fetchedAt = ref<number | null>(null)
let busy = false

/** 取一次活跃告警 */
async function fetch() {
  if (!allowed.value || busy) return
  busy = true
  const limit = props.config.limit ?? 10
  const base = { state: 'ACTIVE' as const, ...scopeParams(props.config.scope), page: 1, size: limit }
  const severities = props.config.severities ?? []
  try {
    const pages = severities.length === 0 || severities.length === 3
      ? [await listAlarms(base)]
      : await Promise.all(severities.map((severity) => listAlarms({ ...base, severity })))
    alarms.value = pages
      .flatMap((p) => p.items)
      .sort((a, b) => Date.parse(b.openedAt) - Date.parse(a.openedAt))
      .slice(0, limit)
    failed.value = false
    scopeMissing.value = false
    fetchedAt.value = Date.now()
  } catch (e) {
    alarms.value = []
    scopeMissing.value = problemCode(e) === 'ORGANIZATION_NOT_FOUND'
    failed.value = !scopeMissing.value
  } finally {
    busy = false
    loading.value = false
  }
}

const message = computed(() => (!allowed.value ? t('dashboard.widget.alarmNoAccess') : scopeMissing.value ? scopeNotFound() : null))

function open(a: AlarmView) {
  void router.push({ name: 'alarm-detail', params: { id: a.id } })
}

watch(() => props.round, () => void fetch())
watch(() => JSON.stringify([props.config.scope, props.config.severities, props.config.limit]), () => void fetch())
onMounted(() => void fetch())
</script>

<template>
  <WidgetCard :title="title" :time="fetchedAt" :loading="allowed && loading" :error="allowed && failed" :message="message" @retry="fetch">
    <div class="list">
      <div v-if="alarms.length === 0" class="muted">{{ $t('dashboard.widget.noActiveAlarms') }}</div>
      <div v-for="a in alarms" :key="a.id" class="row" data-test="alarm-row" role="link" tabindex="0" @click="open(a)" @keydown.enter="open(a)">
        <AlarmSeverityTag :severity="a.severity" />
        <span class="device" :title="a.deviceKey">{{ a.deviceName ?? a.deviceKey }}</span>
        <span class="rule">{{ a.ruleName }}</span>
        <span class="time"><RelativeTime :value="a.openedAt" /></span>
      </div>
    </div>
  </WidgetCard>
</template>

<style scoped>
.list {
  flex: 1;
  min-height: 0;
  overflow: auto;
}
.row {
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
  padding: var(--cd-space-1) 0;
  border-bottom: 1px solid var(--cd-panel-border);
  cursor: pointer;
}
.row:hover {
  background: var(--el-fill-color-light);
}
.device,
.rule {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--el-text-color-regular);
}
.time {
  flex: none;
  font-size: 12px;
  color: var(--cd-text-muted);
}
.muted {
  color: var(--cd-text-muted);
  text-align: center;
  padding-top: var(--cd-space-3);
}
</style>
