<script setup lang="ts">
/**
 * 规则运行时（平台管理员）：总线布局卡（epoch、流条数 S、切换状态与扩容入口）、各流状态表（积压以秒与百分比显示，
 * 比例 ≥ 50 % 标警示色）、存活实例表，以及按设备 Key 查询规则运行时自检计数。
 * 页面可见时每 5 秒刷新状态，页面隐藏即暂停、重新可见立即刷新，卸载时清除；扩容只对稳定布局开放（切换中隐藏）。
 * 自检计数取自存档，最多落后一个存档间隔；404 表示暂无数据，503 表示本实例未运行规则运行时。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { isAxiosError } from 'axios'
import { rulesRuntimeApi } from '@/api/rulesRuntime'
import { problemCode, problemMessage } from '@/api/errors'
import type { DeviceCounter, RulesRuntimeStatus, RuntimeStream } from '@/api/types'
import { createVisiblePoller } from '@/composables/usePolling'
import PageHeader from '@/components/PageHeader.vue'

/** 刷新间隔 */
const POLL_MS = 5000
/** 流表格每页条数 */
const STREAM_PAGE_SIZE = 20
/** 积压比例达到该值标警示色 */
const LAG_WARN_RATIO = 0.5

/** 扩容错误码对应的中文提示 */
const SCALE_ERRORS: Record<string, string> = {
  RUNTIME_NOT_READY: '规则运行时尚未就绪：部分流暂无持有者，请稍后再试',
  LAYOUT_SWITCH_IN_PROGRESS: '上一次布局切换尚未完成，请等待切换结束后再扩容',
  LAYOUT_NOT_READY: '总线布局尚未初始化，暂时不能扩容',
}

const data = ref<RulesRuntimeStatus | null>(null)
/** 首次加载失败且还没有任何数据 */
const loadFailed = ref(false)
const loaded = ref(false)
const page = ref(1)
const scaling = ref(false)

const layout = computed(() => data.value?.layout ?? null)
const streams = computed(() => data.value?.streams ?? [])
const instances = computed(() => data.value?.instances ?? [])
const pagedStreams = computed(() =>
  streams.value.slice((page.value - 1) * STREAM_PAGE_SIZE, page.value * STREAM_PAGE_SIZE),
)
/** 布局切换中（存在上一 epoch，含已封口等待旧流删除的阶段） */
const switching = computed(() => layout.value?.prevEpoch != null)

/** 毫秒时间戳的本地显示；没有值时显示「—」 */
function formatTime(ms: number | null | undefined): string {
  return ms == null ? '—' : new Date(ms).toLocaleString('zh-CN', { hour12: false })
}

/** 积压：秒 + 百分比，如「2.0 秒（2.0%）」；还没有存档时显示「—」 */
function formatLag(s: RuntimeStream): string {
  if (s.lagMs == null || s.lagRatio == null) {
    return '—'
  }
  return `${(s.lagMs / 1000).toFixed(1)} 秒（${(s.lagRatio * 100).toFixed(1)}%）`
}

/** 积压比例是否达到警示线 */
function lagWarn(s: RuntimeStream): boolean {
  return s.lagRatio != null && s.lagRatio >= LAG_WARN_RATIO
}

/** 字节数的可读显示 */
function formatBytes(n: number | null): string {
  if (n == null) {
    return '—'
  }
  return n < 1024 ? `${n} B` : `${(n / 1024).toFixed(1)} KiB`
}

/** 读取一次状态；失败保留上次数据，首次失败显示可重试的空状态 */
async function load() {
  try {
    data.value = await rulesRuntimeApi.status()
    loadFailed.value = false
  } catch (e) {
    if (data.value === null) {
      loadFailed.value = true
      ElMessage.error(problemMessage(e))
    }
  } finally {
    loaded.value = true
  }
}

const poller = createVisiblePoller(load, POLL_MS)

/** 重试首次加载 */
function retry() {
  loadFailed.value = false
  loaded.value = false
  void load()
}

/** 扩容：确认后把流条数翻倍；失败按错误码给中文提示，并重读状态纠正界面 */
async function scale() {
  const l = layout.value
  if (!l) {
    return
  }
  const target = l.streams * 2
  try {
    await ElMessageBox.confirm(
      `实例数上限从 ${l.streams} 变为 ${target}；切换期间规则处理延迟约 30～60 秒，入库不受影响`,
      '扩容',
      { confirmButtonText: '扩容', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  scaling.value = true
  try {
    await rulesRuntimeApi.scale(target)
    ElMessage.success('已开始切换')
  } catch (e) {
    const code = problemCode(e)
    ElMessage.error((code && SCALE_ERRORS[code]) || problemMessage(e))
  } finally {
    scaling.value = false
    await load()
  }
}

const deviceKey = ref('')
const counter = ref<DeviceCounter | null>(null)
/** 自检结果状态：无查询 / 暂无数据 / 本实例未运行规则运行时 */
const counterState = ref<'idle' | 'empty' | 'disabled'>('idle')
const looking = ref(false)

/** 查询设备自检计数 */
async function lookup() {
  const key = deviceKey.value.trim()
  if (!key) {
    ElMessage.warning('请输入设备 Key')
    return
  }
  looking.value = true
  counter.value = null
  counterState.value = 'idle'
  try {
    counter.value = await rulesRuntimeApi.counter(key)
  } catch (e) {
    const status = isAxiosError(e) ? e.response?.status : undefined
    if (status === 404) {
      counterState.value = 'empty'
    } else if (status === 503 && problemCode(e) === 'RUNTIME_DISABLED') {
      counterState.value = 'disabled'
    } else {
      ElMessage.error(problemMessage(e))
    }
  } finally {
    looking.value = false
  }
}

onMounted(() => poller.start())
onBeforeUnmount(() => poller.dispose())

defineExpose({ scale, lookup, deviceKey })
</script>

<template>
  <div class="rules-runtime">
    <PageHeader
      title="规则运行时"
      subtitle="按设备分区处理遥测的规则运行时：总线布局、各流积压与持有者、存活实例，以及设备自检计数。"
    />

    <el-skeleton v-if="!loaded" :rows="6" animated />
    <el-empty v-else-if="loadFailed" description="规则运行时状态加载失败" data-test="load-failed">
      <el-button type="primary" @click="retry">重试</el-button>
    </el-empty>
    <el-empty v-else-if="!layout" description="总线布局尚未初始化" data-test="no-layout" />
    <template v-else>
      <div class="cd-panel block" data-test="layout-card">
        <div class="head">
          <span class="title">总线布局</span>
          <el-button v-if="!switching" type="primary" :loading="scaling" data-test="scale" @click="scale">扩容</el-button>
        </div>
        <el-descriptions :column="3" border>
          <el-descriptions-item label="当前 epoch">{{ layout.epoch }}</el-descriptions-item>
          <el-descriptions-item label="流条数 S">{{ layout.streams }}</el-descriptions-item>
          <el-descriptions-item label="切换状态">
            <template v-if="!switching">无切换</template>
            <template v-else-if="layout.sealedAt == null">进行中（上一 epoch {{ layout.prevEpoch }}，{{ layout.prevStreams }} 条流）</template>
            <template v-else>已封口 {{ formatTime(layout.sealedAt) }}</template>
          </el-descriptions-item>
          <el-descriptions-item label="切换时刻">{{ formatTime(layout.switchedAt) }}</el-descriptions-item>
          <el-descriptions-item v-if="switching" label="旧流最早删除">{{ formatTime(layout.prevDeleteAfter) }}</el-descriptions-item>
          <el-descriptions-item label="迟到条目（本实例）">{{ layout.lateEpochEntries }}</el-descriptions-item>
        </el-descriptions>
      </div>

      <div class="cd-panel block">
        <div class="head"><span class="title">流状态</span></div>
        <el-table :data="pagedStreams" data-test="stream-table">
          <el-table-column prop="index" label="流" width="70" />
          <el-table-column label="持有者" min-width="140">
            <template #default="{ row }">{{ row.owner ?? '无持有者' }}</template>
          </el-table-column>
          <el-table-column label="积压" min-width="150">
            <template #default="{ row }">
              <span :class="{ 'lag-warn': lagWarn(row) }">{{ formatLag(row) }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="slots" label="状态槽数" width="100" />
          <el-table-column label="状态大小" width="110">
            <template #default="{ row }">{{ formatBytes(row.stateBytes) }}</template>
          </el-table-column>
          <el-table-column label="最近存档" min-width="160">
            <template #default="{ row }">{{ formatTime(row.checkpointAt) }}</template>
          </el-table-column>
        </el-table>
        <el-pagination
          v-if="streams.length > STREAM_PAGE_SIZE"
          v-model:current-page="page"
          class="pager"
          layout="total, prev, pager, next"
          :page-size="STREAM_PAGE_SIZE"
          :total="streams.length"
        />
      </div>

      <div class="cd-panel block">
        <div class="head"><span class="title">运行时实例</span></div>
        <el-table :data="instances" data-test="instance-table">
          <template #empty><el-empty description="没有存活的实例" :image-size="60" /></template>
          <el-table-column prop="instanceId" label="实例" min-width="200" />
          <el-table-column prop="heldStreams" label="持有流数" width="110" />
          <el-table-column label="最近心跳" min-width="170">
            <template #default="{ row }">{{ formatTime(row.heartbeatAt) }}</template>
          </el-table-column>
        </el-table>
      </div>
    </template>

    <div class="cd-panel block">
      <div class="head"><span class="title">设备自检</span></div>
      <el-form inline @submit.prevent="lookup">
        <el-form-item label="设备 Key">
          <el-input v-model="deviceKey" placeholder="输入设备 Key" clearable data-test="device-key" @keyup.enter="lookup" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="looking" data-test="lookup" @click="lookup">查询</el-button>
        </el-form-item>
      </el-form>
      <el-descriptions v-if="counter" :column="3" border data-test="counter">
        <el-descriptions-item label="去重计数">{{ counter.dedupProperties }}</el-descriptions-item>
        <el-descriptions-item label="原始条数">{{ counter.rawProperties }}</el-descriptions-item>
        <el-descriptions-item label="消息数">{{ counter.messages }}</el-descriptions-item>
        <el-descriptions-item label="最大 ts">{{ formatTime(counter.maxTs) }}</el-descriptions-item>
        <el-descriptions-item label="上下线次数">上线 {{ counter.connects }} / 下线 {{ counter.disconnects }}</el-descriptions-item>
        <el-descriptions-item label="存档时间">{{ formatTime(counter.updatedAt) }}</el-descriptions-item>
      </el-descriptions>
      <el-empty v-else-if="counterState === 'empty'" description="暂无数据" :image-size="60" data-test="counter-empty" />
      <el-alert
        v-else-if="counterState === 'disabled'"
        type="warning"
        :closable="false"
        show-icon
        title="本实例未运行规则运行时，无法读取自检计数，请稍后重试"
        data-test="counter-disabled"
      />
      <div class="hint">计数取自存档，最多落后一个存档间隔。</div>
    </div>
  </div>
</template>

<style scoped>
.block {
  margin-bottom: var(--cd-space-4);
}
.head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: var(--cd-space-3);
}
.title {
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.lag-warn {
  color: var(--el-color-warning);
  font-weight: 600;
}
.pager {
  margin-top: var(--cd-space-3);
  justify-content: flex-end;
}
.hint {
  margin-top: var(--cd-space-2);
  color: var(--cd-text-muted);
  font-size: 12px;
}
</style>
