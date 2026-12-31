<script setup lang="ts">
/**
 * 批量任务详情（V0.4-A3 spec 8.4，路由 /batch-jobs/:id）：头部（名称、状态、暂停原因说明）、内容与执行参数、
 * 进度与失败率、控制按钮（暂停 / 继续 / 取消、对失败设备新建任务）和设备明细表（可按状态筛选，原因为中文，设备链到详情的
 * 「影子」「控制」「凭据」或「固件」标签，按任务类型分派；批量轮换密钥的原因按轮换记录译成中文，V0.4-B；
 * 批量升级固件显示目标版本（固件包已删除时注明），原因按升级记录译成中文，「设备未响应升级」说明之后的结果见设备固件记录，V0.4-C）。
 * - 运行中每 3 秒刷新任务与当前明细页（setTimeout 链，上一轮结束后再等 3 秒，不重叠）；任务进入终态后再刷新一次即停，
 *   卸载或切换任务时停止，已在途的响应按代数丢弃。
 * - 灰度暂停说明首批结果与剩余台数，阈值暂停说明失败率，固件包已删除的暂停说明须取消后用新包重建并隐藏「继续」；
 *   只读身份隐藏全部写操作。
 */
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { Refresh } from '@element-plus/icons-vue'
import { batchJobApi } from '@/api/batchJobs'
import { problemMessage } from '@/api/errors'
import type { BatchItemState, BatchItemView, BatchJobView } from '@/api/types'
import {
  failureRate,
  isJobFinal,
  ITEM_STATE_OPTIONS,
  itemReasonText,
  itemStateMeta,
  JOB_TYPE_LABELS,
  jobStateMeta,
  pauseExplain,
  canResume,
  sampleRate,
  payloadSummary,
  refColumnLabel,
  deviceTabForJob,
  targetSummary,
} from '@/utils/batchJob'
import { formatDateTime } from '@/utils/format'
import { PAGE_SIZES } from '@/utils/pagination'
import { useBreadcrumb } from '@/composables/useBreadcrumb'
import { useTable } from '@/composables/useTable'
import { useBatchJobActions } from '@/composables/useBatchJobActions'
import PageHeader from '@/components/PageHeader.vue'
import FilterBar from '@/components/FilterBar.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import BatchProgress from '@/components/BatchProgress.vue'

/** 轮询间隔：运行中每 3 秒刷新一次 */
const POLL_INTERVAL_MS = 3000

const props = defineProps<{ id: string }>()
const router = useRouter()
const { t, locale } = useI18n()
const { setName } = useBreadcrumb()
const { busy, canControl, pause, resume, cancel } = useBatchJobActions()

const jobId = computed(() => Number(props.id))
const job = ref<BatchJobView | null>(null)
const jobLoaded = ref(false)
/** 首次读取失败的错误对象；文字在渲染时按当前语言取 */
const jobFailure = shallowRef<unknown>(null)
const jobError = computed(() => (jobFailure.value ? problemMessage(jobFailure.value) : ''))
const stateFilter = ref<BatchItemState | ''>('')

const { items, total, page, size, loading, loaded, failed, load: loadItems, onSizeChange, onPageChange } = useTable<BatchItemView>(
  (p, s) => batchJobApi.items(jobId.value, p, s, stateFilter.value || undefined),
)

const meta = computed(() => (job.value ? jobStateMeta(job.value.state, job.value.pauseReason) : null))
const explain = computed(() => (job.value ? pauseExplain(job.value) : ''))
const rate = computed(() => (job.value ? failureRate(job.value.counts) : null))
/** 本阶段（上次继续之后）的失败率：服务端按它判断是否超阈值 */
const stageRate = computed(() => (job.value ? sampleRate(job.value.thresholdSample) : null))
const manageable = computed(() => (job.value ? canControl(job.value) : false))
const final = computed(() => (job.value ? isJobFinal(job.value.state) : false))
const canRetry = computed(() => manageable.value && job.value !== null && job.value.counts.failed + job.value.counts.unknown > 0)
/** 设备链到详情的哪个标签：设期望值看影子，调用服务看控制，轮换密钥看凭据 */
const deviceTab = computed(() => (job.value ? deviceTabForJob(job.value.type) : 'control'))

/* ---------- 轮询 ---------- */

let generation = 0
let timer: ReturnType<typeof setTimeout> | undefined

/** 停止轮询：清计时器并让在途响应作废 */
function stopPolling() {
  generation++
  if (timer !== undefined) clearTimeout(timer)
  timer = undefined
}

/**
 * 读最新任务；silent 为 true（轮询）时不显示加载遮罩。切换任务或卸载后（代数变化）的迟到响应被丢弃。
 * @returns 是否成功读到
 */
async function fetchJob(): Promise<boolean> {
  const gen = generation
  try {
    const next = await batchJobApi.get(jobId.value)
    if (gen !== generation) return false
    job.value = next
    jobFailure.value = null
    setName(next.name)
    return true
  } catch (e) {
    if (gen !== generation) return false
    if (!job.value) jobFailure.value = e
    return false
  } finally {
    if (gen === generation) jobLoaded.value = true
  }
}

/** 静默刷新当前明细页（不触发表格加载遮罩，也不改页码）；失败忽略，下一轮再试 */
async function refreshItems() {
  const gen = generation
  try {
    const res = await batchJobApi.items(jobId.value, page.value, size.value, stateFilter.value || undefined)
    if (gen !== generation) return
    items.value = res.items
    total.value = res.total
  } catch {
    // 下一轮再试
  }
}

/** 安排下一轮：任务未到终态才继续 */
function schedule() {
  const gen = generation
  timer = setTimeout(async () => {
    timer = undefined
    if (gen !== generation) return
    await fetchJob()
    if (gen !== generation) return
    await refreshItems()
    if (gen !== generation) return
    if (job.value && !isJobFinal(job.value.state)) schedule()
  }, POLL_INTERVAL_MS)
}

/** 首次进入或切换任务：读任务与第一页明细，之后按需轮询 */
async function init() {
  stopPolling()
  job.value = null
  jobLoaded.value = false
  jobFailure.value = null
  page.value = 1
  await Promise.all([fetchJob(), loadItems()])
  // 赋值经过 await，TS 会把前面置空的 job.value 窄化为 null，这里按实际类型重读
  const current = job.value as BatchJobView | null
  if (current && !isJobFinal(current.state)) schedule()
}

/** 手动刷新：重读任务与明细；任务仍在进行时确保轮询在运行 */
async function refresh() {
  await Promise.all([fetchJob(), loadItems()])
  if (job.value && !isJobFinal(job.value.state) && timer === undefined) schedule()
}

/** 按状态筛选明细，回到第 1 页 */
function search() {
  page.value = 1
  return loadItems()
}

/** 清空明细筛选 */
function resetFilter() {
  stateFilter.value = ''
  return search()
}

/** 执行控制操作；成功后用返回的视图更新并确保继续轮询（继续任务后需要重新开始轮询） */
async function control(action: (j: BatchJobView) => Promise<BatchJobView | null>) {
  if (!job.value) return
  const next = await action(job.value)
  if (!next) {
    await fetchJob()
    return
  }
  job.value = next
  await refreshItems()
  if (!isJobFinal(next.state) && timer === undefined) schedule()
}

/** 以本任务失败与结果未知的设备为目标新建任务：向导按 fromJobId 预填（spec 6.4） */
function retryFailed() {
  void router.push({ name: 'batch-job-create', query: { fromJobId: String(jobId.value) } })
}

watch(() => props.id, () => void init())
onMounted(() => void init())
onBeforeUnmount(stopPolling)

defineExpose({ stateFilter, search })
</script>

<template>
  <div>
    <el-skeleton v-if="!jobLoaded" :rows="6" animated />
    <el-empty v-else-if="!job" :description="jobError || t('batch.detail.notFound')">
      <el-button type="primary" @click="router.push({ name: 'batch-jobs' })">{{ $t('batch.detail.backToList') }}</el-button>
    </el-empty>
    <template v-else>
      <PageHeader :title="job.name">
        <template #subtitle>
          <el-tag v-if="meta" data-test="state-tag" :type="meta.tagType" disable-transitions>{{ meta.label }}</el-tag>
          <span class="cd-muted"> · {{ JOB_TYPE_LABELS[job.type] }} · {{ job.productName ?? job.productKey }}</span>
        </template>
        <template #actions>
          <el-button :icon="Refresh" @click="refresh">{{ $t('common.refresh') }}</el-button>
          <template v-if="manageable">
            <el-button v-if="job.state === 'RUNNING'" data-test="pause" :loading="busy" @click="control(pause)">{{ $t('batch.action.pause') }}</el-button>
            <el-button v-if="canResume(job)" data-test="resume" type="primary" :loading="busy" @click="control(resume)">{{ $t('batch.action.resume') }}</el-button>
            <el-button v-if="job.state === 'RUNNING' || job.state === 'PAUSED'" data-test="cancel" type="danger" plain :loading="busy" @click="control(cancel)">{{ $t('batch.action.cancelJob') }}</el-button>
          </template>
          <el-button v-if="canRetry" data-test="retry-failed" @click="retryFailed">{{ $t('batch.detail.retryFailed') }}</el-button>
        </template>
      </PageHeader>

      <el-alert
        v-if="explain"
        data-test="pause-explain"
        :type="job.pauseReason === 'THRESHOLD' || job.pauseReason === 'PERMISSION' || job.pauseReason === 'PACKAGE_DELETED' ? 'warning' : 'info'"
        show-icon
        :closable="false"
        :title="explain"
        class="explain"
      />

      <div class="cd-panel section">
        <h3 class="section-title">{{ $t('batch.detail.progress') }}</h3>
        <BatchProgress :counts="job.counts" show-legend />
        <p class="cd-muted rate">
          {{ $t('batch.detail.total', { total: job.counts.total }) }} <span data-test="failure-rate">{{ rate === null ? '—' : `${rate}%` }}</span>
          {{ $t('batch.detail.stageRate') }} <span data-test="stage-rate">{{ stageRate === null ? '—' : `${stageRate}%` }}</span>
          {{ $t('batch.detail.thresholdNote', { threshold: job.failureThreshold, min: job.minSamplesForThreshold }) }}
        </p>
      </div>

      <div class="cd-panel section">
        <h3 class="section-title">{{ $t('batch.detail.info') }}</h3>
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item :label="$t('batch.detail.content')">{{ payloadSummary(job) }}</el-descriptions-item>
          <el-descriptions-item v-if="job.type === 'UPGRADE_FIRMWARE'" :label="$t('batch.detail.targetVersion')">
            <span data-test="target-version">{{ job.targetVersion ?? t('batch.detail.targetVersionDeleted') }}</span>
          </el-descriptions-item>
          <el-descriptions-item :label="$t('batch.detail.target')">{{ targetSummary(job.target) }}</el-descriptions-item>
          <el-descriptions-item :label="$t('batch.detail.rate')">{{ $t('batch.detail.rateValue', { rate: job.rate, max: job.maxInFlight }, job.rate) }}</el-descriptions-item>
          <el-descriptions-item :label="$t('batch.detail.canary')">{{ job.canarySize > 0 ? $t('batch.detail.canaryValue', { n: job.canarySize }, job.canarySize) : $t('batch.detail.noCanary') }}</el-descriptions-item>
          <el-descriptions-item :label="$t('batch.list.createdBy')">
            {{ job.createdByName ?? '—' }}<span v-if="job.impersonated" class="cd-muted">{{ $t('batch.detail.byPlatform') }}</span>
          </el-descriptions-item>
          <el-descriptions-item :label="$t('batch.detail.resumedBy')">
            <template v-if="job.resumedByName">{{ job.resumedByName }}{{ $t('batch.detail.openParen') }}<RelativeTime :value="job.resumedAt" />{{ $t('batch.detail.closeParen') }}</template>
            <template v-else>—</template>
          </el-descriptions-item>
          <el-descriptions-item :label="$t('common.createdAt')">{{ formatDateTime(job.createdAt) }}</el-descriptions-item>
          <el-descriptions-item :label="$t('batch.detail.deadline')">{{ formatDateTime(job.deadline) }}</el-descriptions-item>
          <el-descriptions-item :label="$t('batch.detail.startedAt')">{{ formatDateTime(job.startedAt) }}</el-descriptions-item>
          <el-descriptions-item :label="$t('batch.detail.finishedAt')">{{ formatDateTime(job.finishedAt) }}</el-descriptions-item>
        </el-descriptions>
        <p v-if="final" class="cd-muted rate">{{ $t('batch.detail.final', { time: formatDateTime(job.trackingUntil) }) }}</p>
      </div>

      <div class="cd-panel section">
        <h3 class="section-title">{{ $t('batch.detail.devices') }}</h3>
        <FilterBar @search="search" @reset="resetFilter">
          <el-form-item :label="$t('common.status')">
            <el-select v-model="stateFilter" clearable :placeholder="$t('common.all')" class="filter-select">
              <el-option v-for="o in ITEM_STATE_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
            </el-select>
          </el-form-item>
        </FilterBar>
        <el-skeleton v-if="!loaded" :rows="4" animated />
        <template v-else>
          <el-table v-loading="loading" data-test="items-table" :data="items" row-key="seq">
            <el-table-column :label="$t('batch.detail.device')" min-width="200">
              <template #default="{ row }">
                <span v-if="row.deviceDeleted" class="cd-muted">{{ $t('batch.detail.deleted', { key: row.deviceKey }) }}</span>
                <router-link v-else :to="{ name: 'device-detail', params: { deviceKey: row.deviceKey }, query: { tab: deviceTab } }">
                  {{ row.deviceName ?? row.deviceKey }}
                </router-link>
                <div v-if="!row.deviceDeleted" class="cd-muted">{{ row.deviceKey }}</div>
              </template>
            </el-table-column>
            <el-table-column :label="$t('common.status')" :width="locale === 'en' ? 130 : 110">
              <template #default="{ row }">
                <el-tag :type="itemStateMeta(row.state).tagType" disable-transitions>{{ itemStateMeta(row.state).label }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column :label="$t('batch.detail.waiting')" :width="locale === 'en' ? 130 : 90">
              <template #default="{ row }">{{ row.waitingOnline ? $t('common.yes') : '—' }}</template>
            </el-table-column>
            <el-table-column :label="$t('batch.detail.reason')" min-width="220">
              <template #default="{ row }">{{ itemReasonText(row.reason, row.detail, job.type) }}</template>
            </el-table-column>
            <el-table-column :label="refColumnLabel(job.type)" width="190">
              <template #default="{ row }">{{ row.refId ?? '—' }}</template>
            </el-table-column>
            <el-table-column :label="$t('batch.detail.started')" width="120">
              <template #default="{ row }"><RelativeTime :value="row.startedAt" /></template>
            </el-table-column>
            <el-table-column :label="$t('batch.detail.finished')" width="120">
              <template #default="{ row }"><RelativeTime :value="row.finishedAt" /></template>
            </el-table-column>
            <template #empty>
              <el-empty v-if="failed" :description="$t('common.loadFailed')">
                <el-button type="primary" @click="loadItems">{{ $t('common.retry') }}</el-button>
              </el-empty>
              <el-empty v-else :description="stateFilter ? t('batch.detail.noMatch') : t('batch.detail.noItems')" />
            </template>
          </el-table>
          <el-pagination
            v-model:current-page="page"
            v-model:page-size="size"
            class="cd-pager"
            layout="total, sizes, prev, pager, next"
            :page-sizes="PAGE_SIZES"
            :total="total"
            @current-change="onPageChange"
            @size-change="onSizeChange"
          />
        </template>
      </div>
    </template>
  </div>
</template>

<style scoped>
.explain {
  margin-bottom: var(--cd-space-3);
}
.section {
  margin-bottom: var(--cd-space-3);
}
.section-title {
  margin: 0 0 var(--cd-space-3);
  font-size: 15px;
}
.rate {
  margin: var(--cd-space-2) 0 0;
}
.filter-select {
  width: 140px;
}
</style>
