<script setup lang="ts">
/**
 * 数据重放（平台管理员）：按时间范围把总线中保留的原始报文重新写入时序库，用于 InfluxDB 断电丢数后的恢复。
 * 跨度上限 6 小时，提交前在前端先行校验并弹确认；任务运行中每 2 秒轮询状态并可取消，任务结束即停止轮询，
 * 离开页面时清除定时器。从未提交过任务时显示空状态。
 * 取消只在批次之间检查；若此时正处于重试阶梯，要等该阶梯结束（最长约 90 秒）才会停下，所以点击后界面显示「正在取消」直到状态变为已取消；
 * 运行中的状态没有结束时间与错误信息，这两项只在任务结束后出现。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { replayApi } from '@/api/replay'
import { problemMessage } from '@/api/errors'
import type { ReplayState, ReplayStatus } from '@/api/types'
import { startPolling } from '@/composables/usePolling'
import { intlLocale, t, useLocaleRef } from '@/i18n'
import { lazyLabels } from '@/i18n/lazyLabels'
import { confirmAction } from '@/utils/confirm'
import PageHeader from '@/components/PageHeader.vue'

/** 单次重放允许的最大跨度：6 小时，与服务端一致 */
const MAX_SPAN_MS = 6 * 60 * 60 * 1000
/** 运行中的状态轮询间隔 */
const POLL_MS = 2000
/** 连续失败多少次后显示刷新失败提示 */
const POLL_FAIL_HINT = 3

const locale = useLocaleRef()
const range = ref<[Date, Date] | null>(null)
const status = ref<ReplayStatus | null>(null)
const submitting = ref(false)
/** 已发出取消请求但任务尚未停下 */
const cancelRequested = ref(false)
/** 状态轮询连续失败的次数；达到 POLL_FAIL_HINT 后提示「状态刷新失败」 */
const pollFailures = ref(0)
/** 首次读取状态失败且还没有任何状态：此时不能显示「还没有重放过数据」，否则会掩盖正在运行的任务 */
const loadFailed = ref(false)
let stopPoll: (() => void) | null = null

/** 任务是否在运行中（决定是否轮询、是否显示取消按钮） */
const running = computed(() => status.value?.state === 'RUNNING')
/** 从未提交过任务：显示空状态与引导文案 */
const empty = computed(() => !loadFailed.value && (!status.value || status.value.state === 'NONE'))

const STATE_LABELS = lazyLabels<ReplayState>(['NONE', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED'], 'replay.state')

const STATE_TYPES: Record<ReplayState, 'info' | 'primary' | 'success' | 'danger' | 'warning'> = {
  NONE: 'info',
  RUNNING: 'primary',
  SUCCEEDED: 'success',
  FAILED: 'danger',
  CANCELLED: 'warning',
}

/** 毫秒时间戳的本地显示；没有值时显示「—」 */
function formatTime(ms?: number): string {
  return ms === undefined ? '—' : new Date(ms).toLocaleString(intlLocale(), { hourCycle: 'h23' })
}

/** 计数的显示；没有值时显示「—」 */
function formatCount(n?: number): string {
  return n === undefined ? '—' : String(n)
}

/** 耗时：任务结束后按起止时间算秒数；仍在运行时显示「进行中」 */
const elapsed = computed(() => {
  const s = status.value
  if (!s || s.startedAt === undefined) {
    return '—'
  }
  if (s.finishedAt === undefined) {
    return t('replay.running')
  }
  return t('replay.seconds', { seconds: ((s.finishedAt - s.startedAt) / 1000).toFixed(1) })
})

/** 停止轮询并清除定时器 */
function stopPolling() {
  stopPoll?.()
  stopPoll = null
}

/** 运行中才轮询：状态变为非运行中立即停表 */
function syncPolling() {
  if (running.value) {
    if (!stopPoll) {
      stopPoll = startPolling(poll, POLL_MS)
    }
  } else {
    stopPolling()
  }
}

/** 轮询一次状态；失败保留上次状态并累计失败次数，等下一轮 */
async function poll() {
  try {
    status.value = await replayApi.status()
    pollFailures.value = 0
  } catch {
    pollFailures.value++
    return
  }
  if (!running.value) {
    cancelRequested.value = false
    stopPolling()
  }
}

/** 首次进入时读取一次状态，运行中则开始轮询 */
async function load() {
  try {
    status.value = await replayApi.status()
    loadFailed.value = false
  } catch (e) {
    loadFailed.value = status.value === null
    ElMessage.error(problemMessage(e))
    return
  }
  syncPolling()
}

/** 静默重读一次状态（提交或取消被拒后用来纠正界面，例如 409 说明已有任务在运行）；失败不再提示 */
async function refresh() {
  try {
    status.value = await replayApi.status()
  } catch {
    return
  }
  syncPolling()
}

/** 提交重放：校验时间范围与跨度、弹确认、提交后开始轮询 */
async function start() {
  const picked = range.value
  if (!picked) {
    ElMessage.warning(t('replay.pickRange'))
    return
  }
  const from = picked[0].getTime()
  const to = picked[1].getTime()
  if (from >= to) {
    ElMessage.warning(t('replay.order'))
    return
  }
  if (to - from > MAX_SPAN_MS) {
    ElMessage.warning(t('replay.span'))
    return
  }
  try {
    await confirmAction(t('replay.confirm', { from: formatTime(from), to: formatTime(to) }), t('replay.startButton'), {
      confirmButtonText: t('replay.startButton'),
      type: 'warning',
    })
  } catch {
    return
  }
  submitting.value = true
  try {
    cancelRequested.value = false
    status.value = await replayApi.start({ from, to })
    syncPolling()
  } catch (e) {
    ElMessage.error(problemMessage(e))
    await refresh()
  } finally {
    submitting.value = false
  }
}

/** 请求取消正在运行的任务；服务端只在批次之间检查，最长约 90 秒后才真正停下 */
async function cancel() {
  try {
    await confirmAction(t('replay.cancelConfirm'), t('replay.cancelTitle'), {
      confirmButtonText: t('replay.cancelTitle'),
      cancelButtonText: t('replay.keepRunning'),
      type: 'warning',
    })
  } catch {
    return
  }
  try {
    status.value = await replayApi.cancel()
    cancelRequested.value = running.value
    syncPolling()
  } catch (e) {
    ElMessage.error(problemMessage(e))
    await refresh()
  }
}

onMounted(() => {
  void load()
})
onBeforeUnmount(stopPolling)

defineExpose({ range, status, start, cancel })
</script>

<template>
  <div class="replay">
    <PageHeader :title="$t('replay.title')" :subtitle="$t('replay.subtitle')" />

    <div class="cd-panel form">
      <el-form :label-width="locale === 'en' ? '100px' : '88px'" @submit.prevent>
        <el-form-item :label="$t('replay.range')">
          <el-date-picker
            v-model="range"
            type="datetimerange"
            :range-separator="$t('replay.to')"
            :start-placeholder="$t('replay.start')"
            :end-placeholder="$t('replay.end')"
            :disabled="running"
            data-test="range"
          />
          <span class="hint">{{ $t('replay.rangeHint') }}</span>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="submitting" :disabled="running" data-test="start" @click="start">
            {{ $t('replay.startButton') }}
          </el-button>
          <el-button
            v-if="running"
            type="danger"
            plain
            :disabled="cancelRequested"
            data-test="cancel"
            @click="cancel"
          >
            {{ $t(cancelRequested ? 'replay.cancelling' : 'common.cancel') }}
          </el-button>
          <span v-if="running && cancelRequested" class="hint">{{ $t('replay.cancelRequested') }}</span>
          <span v-if="running && pollFailures >= POLL_FAIL_HINT" class="hint" data-test="poll-failed">{{ $t('replay.pollFailed') }}</span>
        </el-form-item>
      </el-form>
    </div>

    <div class="cd-panel task">
      <el-empty v-if="loadFailed" :description="$t('replay.loadFailed')" data-test="load-failed">
        <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
      </el-empty>
      <el-empty v-else-if="empty" :description="$t('replay.empty')">
        <span class="hint">{{ $t('replay.emptyHint') }}</span>
      </el-empty>
      <template v-else-if="status">
        <div class="task-head">
          <span class="task-title">{{ $t('replay.current') }}</span>
          <el-tag :type="STATE_TYPES[status.state]" disable-transitions>{{ STATE_LABELS[status.state] }}</el-tag>
        </div>
        <el-descriptions :column="2" border>
          <el-descriptions-item :label="$t('replay.rangeStart')">{{ formatTime(status.from) }}</el-descriptions-item>
          <el-descriptions-item :label="$t('replay.rangeEnd')">{{ formatTime(status.to) }}</el-descriptions-item>
          <el-descriptions-item :label="$t('replay.submittedAt')">{{ formatTime(status.startedAt) }}</el-descriptions-item>
          <el-descriptions-item :label="$t('replay.elapsed')">{{ elapsed }}</el-descriptions-item>
        </el-descriptions>
        <div class="stats">
          <div class="stat"><span class="stat-label">{{ $t('replay.scanned') }}</span><span class="stat-value">{{ formatCount(status.scanned) }}</span></div>
          <div class="stat"><span class="stat-label">{{ $t('replay.written') }}</span><span class="stat-value">{{ formatCount(status.written) }}</span></div>
          <div class="stat"><span class="stat-label">{{ $t('replay.skipped') }}</span><span class="stat-value">{{ formatCount(status.skipped) }}</span></div>
          <div class="stat"><span class="stat-label">{{ $t('replay.rejected') }}</span><span class="stat-value">{{ formatCount(status.rejected) }}</span></div>
        </div>
        <el-alert v-if="status.error" :title="status.error" type="error" :closable="false" show-icon />
      </template>
    </div>
  </div>
</template>

<style scoped>
.form {
  margin-bottom: var(--cd-space-4);
}
.hint {
  margin-left: var(--cd-space-2);
  color: var(--cd-text-muted);
  font-size: 12px;
}
.task-head {
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
  margin-bottom: var(--cd-space-3);
}
.task-title {
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.stats {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(140px, 1fr));
  gap: var(--cd-space-3);
  margin-top: var(--cd-space-4);
}
.stat {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-1);
}
.stat-label {
  color: var(--cd-text-muted);
  font-size: 12px;
}
.stat-value {
  color: var(--el-text-color-primary);
  font-size: 22px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
</style>
