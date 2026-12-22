<script setup lang="ts">
/**
 * 报表计划详情（V0.6-C spec 11，/reports/:id）：定义卡片（类型、范围、频率、参数、收件人、负责人、下次运行、启用状态与自动停用原因）与
 * 头部操作（编辑、启用 / 停用、立即运行、删除，按 permissions.manage 显示，只读身份隐藏）；运行记录表格（每页 10 条）：周期、触发方式
 * （定时 / 手动 · 操作人）、状态与原因中文、行数、大小、收件人数、时刻与「下载」（canDownload 且有文件时显示，经 axios 以 Blob 下载，同 V0.6-B 导出）。
 * 有未结束的运行（等待生成、生成中；邮件通道已配置时还有待发送）且页面可见时每 5 秒刷新运行记录，全部结束后停止，页面隐藏时暂停；
 * 邮件通道未配置时表格上方提示「邮件通道未配置，报表只生成、不发送」。面包屑「概览 / 报表 / <名称>」，标题「<名称> · Conduit」。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import {
  deleteReportSchedule,
  disableReportSchedule,
  downloadReportRun,
  enableReportSchedule,
  getReportSchedule,
  listReportRuns,
  runReportNow,
  type ReportRun,
  type ReportSchedule,
} from '@/api/reports'
import { useTable } from '@/composables/useTable'
import { useExport } from '@/composables/useExport'
import { useBreadcrumb } from '@/composables/useBreadcrumb'
import { formatDateTime } from '@/utils/format'
import { PAGE_SIZES } from '@/utils/pagination'
import {
  REPORT_TYPE_LABELS,
  SEVERITY_OPTIONS,
  disabledReasonText,
  frequencyText,
  reportErrorMessage,
  runHasFile,
  runReasonText,
  runStateText,
  runStateType,
  runUnfinished,
  scopeText,
} from '@/utils/report'
import PageHeader from '@/components/PageHeader.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import ReportScheduleDialog from '@/components/report/ReportScheduleDialog.vue'

const props = defineProps<{ id: string }>()

const router = useRouter()
const { setName } = useBreadcrumb()
const { exporting, run: download } = useExport()

/** 有未结束的运行时刷新运行记录的间隔 */
const REFRESH_MS = 5_000

const scheduleId = computed(() => Number(props.id))
const schedule = ref<ReportSchedule | null>(null)
const loadError = ref('')
/** 邮件通道是否已配置（取自运行记录响应） */
const channelConfigured = ref(true)

/** 取计划定义 */
async function loadSchedule(): Promise<void> {
  try {
    schedule.value = await getReportSchedule(scheduleId.value)
    loadError.value = ''
    setName(schedule.value.name)
  } catch (e) {
    loadError.value = reportErrorMessage(e)
  }
}

const runs = useTable<ReportRun>(async (p, s) => {
  const res = await listReportRuns(scheduleId.value, p, s)
  channelConfigured.value = res.channelConfigured
  return res
})
const { items, total, page, size, loading, loaded, failed, onSizeChange, onPageChange } = runs

/* ---------- 未结束的运行：每 5 秒刷新 ---------- */

let timer: ReturnType<typeof setTimeout> | null = null
let disposed = false

function clearTimer() {
  if (timer) clearTimeout(timer)
  timer = null
}

/** 本页是否还有未结束的运行 */
const hasUnfinished = computed(() => items.value.some((r) => runUnfinished(r, channelConfigured.value)))

/** 有未结束的运行且页面可见时安排下一次刷新，否则不安排 */
function schedulePoll() {
  clearTimer()
  if (disposed || document.hidden || !hasUnfinished.value) return
  timer = setTimeout(() => {
    timer = null
    void loadRuns()
  }, REFRESH_MS)
}

/** 加载运行记录并按结果决定是否继续刷新 */
async function loadRuns(): Promise<void> {
  await runs.load()
  schedulePoll()
}

/** 页面隐藏时暂停；重新可见时立即刷新一次（之后按需继续） */
function onVisibility() {
  if (document.hidden) {
    clearTimer()
  } else if (hasUnfinished.value) {
    void loadRuns()
  }
}

/* ---------- 显示 ---------- */

/** 告警汇总的级别文案；空为全部 */
function severityText(s: ReportSchedule): string {
  const list = s.params.severities ?? []
  if (list.length === 0) return '全部级别'
  return SEVERITY_OPTIONS.filter((o) => list.includes(o.value)).map((o) => o.label).join('、')
}

function recipientsText(s: ReportSchedule): string {
  return s.recipients.length ? s.recipients.map((r) => r.displayName || r.username).join('、') : '—'
}

/** 触发方式：定时 / 手动 · 操作人 */
function triggerText(r: ReportRun): string {
  if (r.trigger === 'SCHEDULED') return '定时'
  return r.triggeredByName ? `手动 · ${r.triggeredByName}` : '手动'
}

/** 文件大小：B / KB / MB */
function sizeText(bytes: number | null): string {
  if (bytes === null || bytes === undefined) return '—'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

function countText(n: number | null): string {
  return n === null || n === undefined ? '—' : String(n)
}

/** 运行的时刻：已发送取发送时刻，已生成取生成时刻，否则取创建时刻 */
function runTime(r: ReportRun): string {
  return formatDateTime(r.sentAt ?? r.generatedAt ?? r.createdAt)
}

/** 是否显示「下载」：服务端 canDownload 且确有文件 */
function downloadable(r: ReportRun): boolean {
  return r.canDownload && runHasFile(r)
}

/* ---------- 操作 ---------- */

const dialogVisible = ref(false)

async function confirmed(message: string, title: string, confirmButtonText: string): Promise<boolean> {
  try {
    await ElMessageBox.confirm(message, title, { type: 'warning', confirmButtonText, cancelButtonText: '取消' })
    return true
  } catch {
    return false
  }
}

/** 启用（确认负责人变化）/ 停用 */
async function toggle(): Promise<void> {
  const s = schedule.value
  if (!s) return
  if (!s.enabled && !(await confirmed(`启用报表「${s.name}」？启用后报表将以你的权限生成（你将成为负责人）。`, '启用报表', '启用'))) return
  try {
    schedule.value = await (s.enabled ? disableReportSchedule(s.id) : enableReportSchedule(s.id))
    ElMessage.success(schedule.value.enabled ? '已启用' : '已停用')
  } catch (e) {
    ElMessage.error(reportErrorMessage(e))
  }
}

/** 立即运行（确认后），之后刷新运行记录 */
async function runNow(): Promise<void> {
  const s = schedule.value
  if (!s) return
  if (!(await confirmed(`立即生成「${s.name}」最近一个完整周期的报表，并发送邮件给全部收件人。`, '立即运行', '立即运行'))) return
  try {
    await runReportNow(s.id)
    ElMessage.success('已开始生成')
    page.value = 1
    await loadRuns()
  } catch (e) {
    ElMessage.error(reportErrorMessage(e))
  }
}

/** 删除（确认后）并回到列表 */
async function remove(): Promise<void> {
  const s = schedule.value
  if (!s) return
  if (!(await confirmed(`删除报表计划「${s.name}」？运行记录与文件一并删除，不可恢复。`, '删除报表', '删除'))) return
  try {
    await deleteReportSchedule(s.id)
    ElMessage.success('已删除')
    await router.push({ name: 'reports' })
  } catch (e) {
    ElMessage.error(reportErrorMessage(e))
  }
}

/** 保存编辑后用返回的视图刷新定义 */
function onSaved(saved: ReportSchedule) {
  schedule.value = saved
  setName(saved.name)
}

/** 下载运行文件（Blob，文件名取服务端） */
function downloadRun(r: ReportRun): Promise<boolean> {
  return download(() => downloadReportRun(r.id))
}

onMounted(() => {
  document.addEventListener('visibilitychange', onVisibility)
  void loadSchedule()
  void loadRuns()
})

onBeforeUnmount(() => {
  disposed = true
  clearTimer()
  document.removeEventListener('visibilitychange', onVisibility)
})
</script>

<template>
  <div>
    <PageHeader :title="schedule?.name ?? '报表'" :subtitle="schedule?.description ?? undefined">
      <template #actions>
        <el-button :icon="Refresh" :loading="loading" @click="loadRuns">刷新</el-button>
        <template v-if="schedule?.permissions.manage">
          <el-button data-test="edit" @click="dialogVisible = true">编辑</el-button>
          <el-button data-test="toggle" @click="toggle">{{ schedule.enabled ? '停用' : '启用' }}</el-button>
          <el-button data-test="run" type="primary" @click="runNow">立即运行</el-button>
          <el-button data-test="delete" type="danger" plain @click="remove">删除</el-button>
        </template>
      </template>
    </PageHeader>

    <el-alert v-if="loadError" :title="loadError" type="error" :closable="false" show-icon class="block" />

    <div v-if="schedule" class="cd-panel block" data-test="definition">
      <el-descriptions :column="2" border>
        <el-descriptions-item label="类型">{{ REPORT_TYPE_LABELS[schedule.type] ?? schedule.type }}</el-descriptions-item>
        <el-descriptions-item label="范围">{{ scopeText(schedule.scope) }}</el-descriptions-item>
        <el-descriptions-item label="频率">{{ frequencyText(schedule) }}</el-descriptions-item>
        <el-descriptions-item label="下次运行"><RelativeTime :value="schedule.nextRunAt" /></el-descriptions-item>
        <el-descriptions-item label="内容">
          <template v-if="schedule.type === 'ALARM_SUMMARY'">{{ severityText(schedule) }}</template>
          <template v-else-if="schedule.type === 'DEVICE_STATUS'">生成时刻的设备状态快照</template>
          <template v-else>
            产品 {{ schedule.params.productKey }} · {{ schedule.params.deviceKeys?.length ?? 0 }} 台设备 · 测点 {{ (schedule.params.properties ?? []).join('、') }}
          </template>
        </el-descriptions-item>
        <el-descriptions-item label="状态">
          <el-tag :type="schedule.enabled ? 'success' : 'info'" size="small" disable-transitions>{{ schedule.enabled ? '已启用' : '已停用' }}</el-tag>
          <span v-if="schedule.disabledReason" class="disabled-reason">{{ disabledReasonText(schedule.disabledReason) }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="收件人">{{ recipientsText(schedule) }}</el-descriptions-item>
        <el-descriptions-item label="另填邮箱">{{ schedule.extraEmails.length ? schedule.extraEmails.join('、') : '—' }}</el-descriptions-item>
        <el-descriptions-item label="负责人">{{ schedule.ownerName ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="更新">{{ schedule.updatedByName ?? '—' }} · <RelativeTime :value="schedule.updatedAt" /></el-descriptions-item>
      </el-descriptions>
    </div>

    <div class="cd-panel" data-test="runs">
      <h3 class="section-title">运行记录</h3>
      <el-alert
        v-if="!channelConfigured"
        title="邮件通道未配置，报表只生成、不发送"
        type="warning"
        :closable="false"
        show-icon
        class="block"
      />
      <el-skeleton v-if="!loaded" :rows="4" animated />
      <template v-else>
        <el-table v-loading="loading" :data="items" row-key="id">
          <el-table-column label="周期" prop="periodLabel" min-width="170" />
          <el-table-column label="触发" min-width="110">
            <template #default="{ row }">{{ triggerText(row) }}</template>
          </el-table-column>
          <el-table-column label="状态" min-width="170">
            <template #default="{ row }">
              <el-tag :type="runStateType(row.state)" size="small" disable-transitions>{{ runStateText(row.state) }}</el-tag>
              <span v-if="row.reason" class="cd-muted reason">{{ runReasonText(row.reason) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="行数" width="80">
            <template #default="{ row }">{{ countText(row.rowCount) }}</template>
          </el-table-column>
          <el-table-column label="大小" width="90">
            <template #default="{ row }">{{ sizeText(row.sizeBytes) }}</template>
          </el-table-column>
          <el-table-column label="收件人数" width="90">
            <template #default="{ row }">{{ countText(row.recipientCount) }}</template>
          </el-table-column>
          <el-table-column label="时刻" width="170">
            <template #default="{ row }">{{ runTime(row) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button v-if="downloadable(row)" data-test="download" link type="primary" :disabled="exporting" @click="downloadRun(row)">下载</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="failed" description="加载失败，点击重试">
              <el-button type="primary" @click="loadRuns">重试</el-button>
            </el-empty>
            <el-empty v-else description="还没有运行记录，到点后自动生成，也可「立即运行」" />
          </template>
        </el-table>

        <el-pagination
          v-model:current-page="page"
          v-model:page-size="size"
          class="cd-pager"
          layout="total, sizes, prev, pager, next"
          :page-sizes="PAGE_SIZES"
          :total="total"
          @current-change="() => onPageChange().then(schedulePoll)"
          @size-change="() => onSizeChange().then(schedulePoll)"
        />
      </template>
    </div>

    <ReportScheduleDialog v-model="dialogVisible" :schedule-id="scheduleId" @saved="onSaved" />
  </div>
</template>

<style scoped>
.block {
  margin-bottom: 16px;
}
.section-title {
  margin: 0 0 12px;
  font-size: 15px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.reason {
  margin-left: 6px;
  font-size: 12px;
}
.disabled-reason {
  margin-left: 8px;
  font-size: 12px;
  color: var(--el-color-warning);
}
</style>
