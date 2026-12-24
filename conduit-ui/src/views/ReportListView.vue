<script setup lang="ts">
/**
 * 报表计划列表（V0.6-C spec 11，菜单「概览 → 报表」）：名称（链接详情）、类型、范围、频率（如「每周一 08:00 · Asia/Shanghai」）、
 * 下次运行（相对时间，悬停显示绝对时刻）、上次运行（状态标签 + 原因中文）、启用开关（自动停用原因作为提示显示在开关下）与操作
 * （编辑、立即运行、删除）。筛选关键字、类型、启用状态，点「查询」生效并同步到 query（进入时从 query 恢复）；useTable 服务端分页，默认每页 10 条。
 * 「新建报表」按 report.manage 显示；行上的写操作与开关按行级 permissions.manage 显示，只读身份隐藏按钮、开关显示为只读标签。
 * 启用、立即运行、删除都先确认：启用写明以你的权限生成，立即运行写明会发邮件给全部收件人，删除写明运行记录与文件一并删除。
 * 需要 report.read 才能进入（路由 requires）。
 */
import { onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Plus, Refresh } from '@element-plus/icons-vue'
import {
  deleteReportSchedule,
  disableReportSchedule,
  enableReportSchedule,
  listReportSchedules,
  runReportNow,
  type ReportSchedule,
  type ReportScheduleQuery,
  type ReportType,
} from '@/api/reports'
import { useAuthStore } from '@/stores/auth'
import { useTable } from '@/composables/useTable'
import { canManage } from '@/utils/permissions'
import { PAGE_SIZES } from '@/utils/pagination'
import { confirmAction } from '@/utils/confirm'
import {
  REPORT_TYPE_LABELS,
  disabledReasonText,
  frequencyText,
  reportErrorMessage,
  runReasonText,
  runStateText,
  runStateType,
  scopeText,
} from '@/utils/report'
import PageHeader from '@/components/PageHeader.vue'
import FilterBar from '@/components/FilterBar.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import ReportScheduleDialog from '@/components/report/ReportScheduleDialog.vue'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const { t, locale } = useI18n()

const TYPE_VALUES = Object.keys(REPORT_TYPE_LABELS) as ReportType[]

/** query 中的字符串参数 */
function queryText(key: string): string {
  const v = route.query[key]
  return typeof v === 'string' ? v.trim() : ''
}

/** 筛选栏正在编辑的条件；点「查询」才生效。enabled 为 '' / 'true' / 'false' */
const filters = reactive<{ keyword: string; type: ReportType | ''; enabled: '' | 'true' | 'false' }>({
  keyword: queryText('keyword'),
  type: (TYPE_VALUES.includes(queryText('type') as ReportType) ? queryText('type') : '') as ReportType | '',
  enabled: (['true', 'false'].includes(queryText('enabled')) ? queryText('enabled') : '') as '' | 'true' | 'false',
})
/** 已应用的条件：翻页、刷新沿用它 */
let applied: ReportScheduleQuery = toQuery()

/** 把筛选栏条件转成接口参数（空值不带） */
function toQuery(): ReportScheduleQuery {
  const q: ReportScheduleQuery = {}
  const keyword = filters.keyword.trim()
  if (keyword) q.keyword = keyword
  if (filters.type) q.type = filters.type
  if (filters.enabled) q.enabled = filters.enabled === 'true'
  return q
}

const { items, total, page, size, loading, loaded, failed, load, onSizeChange, onPageChange } = useTable<ReportSchedule>((p, s) =>
  listReportSchedules({ ...applied, page: p, size: s }),
)

/** 应用筛选：同步 query 并回到第 1 页 */
function search(): Promise<void> {
  applied = toQuery()
  const query: Record<string, string> = {}
  if (applied.keyword) query.keyword = applied.keyword
  if (applied.type) query.type = applied.type
  if (applied.enabled !== undefined) query.enabled = String(applied.enabled)
  void router.replace({ query })
  page.value = 1
  return load()
}

function reset(): Promise<void> {
  Object.assign(filters, { keyword: '', type: '', enabled: '' })
  return search()
}

/** 能否新建：有 report.manage（任一范围；shadow 下为租户管理员） */
function canCreate(): boolean {
  return canManage(auth.user, 'report.manage')
}

/* ---------- 新建 / 编辑 ---------- */

const dialogVisible = ref(false)
const editingId = ref<number | null>(null)

function openCreate() {
  editingId.value = null
  dialogVisible.value = true
}

function openEdit(row: ReportSchedule) {
  editingId.value = row.id
  dialogVisible.value = true
}

/** 保存成功：新建进入详情，编辑刷新列表 */
async function onSaved(saved: ReportSchedule) {
  if (editingId.value === null) {
    await router.push({ name: 'report-detail', params: { id: saved.id } })
    return
  }
  await load()
}

/* ---------- 行操作 ---------- */

/** 用户点了确认框的确认按钮；取消或关闭返回 false */
async function confirmed(message: string, title: string, confirmButtonText: string): Promise<boolean> {
  try {
    await confirmAction(message, title, { type: 'warning', confirmButtonText })
    return true
  } catch {
    return false
  }
}

/**
 * 启用 / 停用；启用先确认负责人变化。
 * @param on 目标状态
 */
async function toggle(row: ReportSchedule, on: boolean): Promise<void> {
  // 启用确认写明将以你的权限生成（spec 6.1）
  if (on && !(await confirmed(t('report.confirm.enableText', { name: row.name }), t('report.confirm.enableTitle'), t('report.action.enable')))) return
  try {
    await (on ? enableReportSchedule(row.id) : disableReportSchedule(row.id))
    ElMessage.success(on ? t('report.msg.enabled') : t('report.msg.disabled'))
  } catch (e) {
    ElMessage.error(reportErrorMessage(e))
  }
  await load()
}

/** 立即运行（确认后）：生成最近一个完整周期并发邮件给全部收件人 */
async function runNow(row: ReportSchedule): Promise<void> {
  if (!(await confirmed(t('report.confirm.runText', { name: row.name }), t('report.action.run'), t('report.action.run')))) return
  try {
    await runReportNow(row.id)
    ElMessage.success(t('report.msg.startedHint'))
    await load()
  } catch (e) {
    ElMessage.error(reportErrorMessage(e))
  }
}

/** 删除（确认后） */
async function remove(row: ReportSchedule): Promise<void> {
  if (!(await confirmed(t('report.confirm.deleteText', { name: row.name }), t('report.confirm.deleteTitle'), t('report.action.delete')))) return
  try {
    await deleteReportSchedule(row.id)
    ElMessage.success(t('common.deleted'))
    await load()
  } catch (e) {
    ElMessage.error(reportErrorMessage(e))
  }
}

onMounted(() => void load())

defineExpose({ filters, search, toggle })
</script>

<template>
  <div>
    <PageHeader :title="$t('report.list.title')" :subtitle="$t('report.list.subtitle')">
      <template #actions>
        <el-button :icon="Refresh" :loading="loading" @click="load">{{ $t('common.refresh') }}</el-button>
        <el-button v-if="canCreate()" data-test="create" type="primary" :icon="Plus" @click="openCreate">{{ $t('report.list.create') }}</el-button>
      </template>
    </PageHeader>

    <div class="cd-panel">
      <FilterBar @search="search" @reset="reset">
        <el-form-item :label="$t('common.name')">
          <el-input v-model="filters.keyword" clearable :placeholder="$t('report.list.searchPlaceholder')" class="filter-input" />
        </el-form-item>
        <el-form-item :label="$t('report.list.type')">
          <el-select v-model="filters.type" clearable :placeholder="$t('common.all')" class="filter-select">
            <el-option v-for="value in TYPE_VALUES" :key="value" :label="REPORT_TYPE_LABELS[value]" :value="value" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('common.status')">
          <el-select v-model="filters.enabled" clearable :placeholder="$t('common.all')" class="filter-select">
            <el-option :label="$t('report.status.enabled')" value="true" />
            <el-option :label="$t('report.status.disabled')" value="false" />
          </el-select>
        </el-form-item>
      </FilterBar>

      <el-skeleton v-if="!loaded" :rows="5" animated />
      <template v-else>
        <el-table v-loading="loading" :data="items" row-key="id">
          <el-table-column :label="$t('common.name')" min-width="180">
            <template #default="{ row }">
              <router-link :to="{ name: 'report-detail', params: { id: row.id } }">{{ row.name }}</router-link>
              <div v-if="row.description" class="cd-muted desc">{{ row.description }}</div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('report.list.type')" :width="locale === 'en' ? 140 : 100">
            <template #default="{ row }">{{ REPORT_TYPE_LABELS[row.type as ReportType] ?? row.type }}</template>
          </el-table-column>
          <el-table-column :label="$t('report.list.scope')" min-width="130">
            <template #default="{ row }">{{ scopeText(row.scope) }}</template>
          </el-table-column>
          <el-table-column :label="$t('report.list.frequency')" min-width="200">
            <template #default="{ row }">{{ frequencyText(row) }}</template>
          </el-table-column>
          <el-table-column :label="$t('report.list.nextRun')" width="110">
            <template #default="{ row }"><span data-test="next-run"><RelativeTime :value="row.nextRunAt" /></span></template>
          </el-table-column>
          <el-table-column :label="$t('report.list.lastRun')" min-width="150">
            <template #default="{ row }">
              <template v-if="row.lastRun">
                <el-tag :type="runStateType(row.lastRun.state)" size="small" disable-transitions>{{ runStateText(row.lastRun.state) }}</el-tag>
                <span v-if="row.lastRun.reason" class="cd-muted reason">{{ runReasonText(row.lastRun.reason) }}</span>
              </template>
              <span v-else class="cd-muted">—</span>
            </template>
          </el-table-column>
          <el-table-column :label="$t('report.list.enabled')" width="150">
            <template #default="{ row }">
              <el-switch
                v-if="row.permissions.manage"
                :model-value="row.enabled"
                :aria-label="$t('report.list.enableAria', { name: row.name })"
                @change="(v: string | number | boolean) => toggle(row, Boolean(v))"
              />
              <el-tag v-else data-test="enabled-tag" :type="row.enabled ? 'success' : 'info'" size="small" disable-transitions>
                {{ row.enabled ? $t('report.status.enabled') : $t('report.status.disabled') }}
              </el-tag>
              <div v-if="row.disabledReason" data-test="disabled-reason" class="disabled-reason">
                {{ disabledReasonText(row.disabledReason) }}
              </div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('common.actions')" :width="locale === 'en' ? 250 : 190" fixed="right">
            <template #default="{ row }">
              <router-link :to="{ name: 'report-detail', params: { id: row.id } }" class="op-link">{{ $t('common.detail') }}</router-link>
              <template v-if="row.permissions.manage">
                <el-button data-test="edit" link type="primary" @click="openEdit(row)">{{ $t('report.action.edit') }}</el-button>
                <el-button data-test="run" link type="primary" @click="runNow(row)">{{ $t('report.action.run') }}</el-button>
                <el-button data-test="delete" link type="danger" @click="remove(row)">{{ $t('report.action.delete') }}</el-button>
              </template>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="failed" :description="$t('common.loadFailed')">
              <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
            </el-empty>
            <el-empty v-else :description="$t('report.list.empty')">
              <el-button v-if="canCreate()" data-test="empty-create" type="primary" @click="openCreate">{{ $t('report.list.create') }}</el-button>
            </el-empty>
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

    <ReportScheduleDialog v-model="dialogVisible" :schedule-id="editingId" @saved="onSaved" />
  </div>
</template>

<style scoped>
.filter-input {
  width: 200px;
}
.filter-select {
  width: 120px;
}
.desc {
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.reason {
  margin-left: 6px;
  font-size: 12px;
}
.disabled-reason {
  margin-top: 2px;
  font-size: 12px;
  line-height: 1.4;
  color: var(--el-color-warning);
}
.op-link {
  margin-right: 12px;
  font-size: 14px;
}
</style>
