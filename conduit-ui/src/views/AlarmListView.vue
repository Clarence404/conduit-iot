<script setup lang="ts">
/**
 * 告警中心（V0.5-B spec 7，菜单「告警 → 告警中心」）：默认显示「活跃与待确认」，可按状态、级别、规则类型、产品、设备与开启时间筛选；
 * 行内「确认」（可填备注）与勾选后「批量确认」（一次最多 100 条），行内「详情」进入详情页。useTable 服务端分页，默认每页 10 条。
 * 可见时每 10 秒刷新（页面隐藏即暂停）；有勾选或确认对话框打开时跳过自动刷新，避免勾选被刷掉。
 * 写操作只对有 alarm.ack 的身份显示（只读身份隐藏勾选列与按钮），行级 canAck 为 false 或已关闭的行不可勾选。
 * V0.6-B（spec 3.5、3.7）：顶部「全部 / 指派给我」快捷切换与筛选区「指派给」（全部 / 我 / 未指派 / 指定用户，用户来自租户级候选人、
 * 约 300 毫秒去抖远程搜索），已应用的 assignee 同步到 query（徽标进入时带 assignee=me）；表格「指派人」列（未指派「—」），
 * 状态列在已关闭且有手工关闭人时加「手工关闭」标签；勾选后出现批量确认 / 指派 / 关闭，结果提示「成功 N 条，跳过 M 条」与原因中文。
 * V0.6-B（spec 4.5）：工具栏「导出 CSV」（有 alarm.read 的身份可见）按已应用的筛选导出（不含未点查询的修改），
 * 列表 total 超过 5 万行时直接提示、不发请求；导出中按钮显示「导出中…」并禁用（见 useExport）。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Download, Refresh } from '@element-plus/icons-vue'
import {
  listAlarms,
  tenantAlarmAssignees,
  type AlarmQuery,
  type AlarmRuleType,
  type AlarmSeverity,
  type AlarmStateFilter,
  type AlarmView,
  type UserRef,
} from '@/api/alarms'
import { manuallyClosed, RULE_TYPE_LABELS, STATE_FILTER_OPTIONS, userLabel } from '@/utils/alarm'
import { PAGE_SIZES } from '@/utils/pagination'
import { useTable } from '@/composables/useTable'
import { useExport } from '@/composables/useExport'
import { EXPORT_MAX_ROWS, exportAlarms } from '@/api/exports'
import { usePermission } from '@/composables/usePermission'
import { createVisiblePoller } from '@/composables/usePolling'
import PageHeader from '@/components/PageHeader.vue'
import FilterBar from '@/components/FilterBar.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import AlarmSeverityTag from '@/components/alarm/AlarmSeverityTag.vue'
import AlarmStateTag from '@/components/alarm/AlarmStateTag.vue'
import AckDialog from '@/components/alarm/AckDialog.vue'
import AlarmAssignDialog from '@/components/alarm/AlarmAssignDialog.vue'
import AlarmHandleDialog from '@/components/alarm/AlarmHandleDialog.vue'
import { useLocaleRef } from '@/i18n'

/** 英文文字更长：部分列宽与表单标签宽在英文界面下加宽（中文布局不变） */
const locale = useLocaleRef()

const REFRESH_MS = 10_000
const SEARCH_DEBOUNCE_MS = 300

const route = useRoute()
const router = useRouter()
const { canAckAlarm, canManageRule, canReadAlarm } = usePermission()
const { exporting, runWithin } = useExport()

/** 筛选栏正在编辑的条件；点「查询」才生效 */
const filters = reactive<{
  state: AlarmStateFilter
  severity: AlarmSeverity | ''
  type: AlarmRuleType | ''
  productKey: string
  deviceKey: string
  range: [Date, Date] | null
  /** 指派筛选：'' 全部、me、none 或用户名 */
  assignee: string
}>({ state: 'OPEN_OR_UNACKED', severity: '', type: '', productKey: '', deviceKey: '', range: null, assignee: queryAssignee() })
/** 已应用的条件：翻页、刷新沿用它 */
let applied: AlarmQuery = filters.assignee ? { state: 'OPEN_OR_UNACKED', assignee: filters.assignee } : { state: 'OPEN_OR_UNACKED' }
/** 快捷切换中「两个都不选」的取值（未指派或指定用户时） */
const QUICK_OTHER = '__other__'
/** 顶部快捷切换的当前值：未筛选为「全部」，me 为「指派给我」，none 或用户名两个都不选 */
const quick = ref<string>(quickValue(applied.assignee))

/** 已应用的 assignee 对应的快捷切换取值 */
function quickValue(assignee: string | undefined): string {
  if (!assignee) return ''
  return assignee === 'me' ? 'me' : QUICK_OTHER
}

/** 路由 query 中的 assignee（不是字符串时视为未筛选） */
function queryAssignee(): string {
  const v = route.query.assignee
  return typeof v === 'string' ? v.trim() : ''
}

const { items, total, page, size, loading, loaded, failed, load, onSizeChange, onPageChange } = useTable<AlarmView>((p, s) =>
  listAlarms({ ...applied, page: p, size: s }),
)

const selected = ref<AlarmView[]>([])
const ackVisible = ref(false)
const ackIds = ref<number[]>([])
const assignVisible = ref(false)
const closeVisible = ref(false)
const handleIds = ref<number[]>([])
/** 勾选项中尚未确认的：批量确认只对它们 */
const unackedSelected = computed(() => selected.value.filter((r) => r.ackedAt === null))

/** 「指派给」下拉的用户候选（租户级，远程搜索） */
const assigneeOptions = ref<UserRef[]>([])
const assigneeLoading = ref(false)
let assigneeTimer: ReturnType<typeof setTimeout> | null = null
let assigneeSeq = 0
/** 当前候选列表对应的关键字（空为不带关键字） */
let assigneeKeyword: string | undefined

/** 取租户级候选人；只采用最后一次请求的结果，失败保留原列表 */
async function loadAssigneeOptions(keyword?: string) {
  const token = ++assigneeSeq
  assigneeKeyword = keyword
  assigneeLoading.value = true
  try {
    const list = await tenantAlarmAssignees(keyword)
    if (token === assigneeSeq) assigneeOptions.value = list
  } catch {
    // 下拉保留原有选项，筛选仍可用「我 / 未指派」
  } finally {
    if (token === assigneeSeq) assigneeLoading.value = false
  }
}

/** 「指派给」下拉的远程搜索：约 300 毫秒去抖 */
function searchAssignees(query: string) {
  if (assigneeTimer) clearTimeout(assigneeTimer)
  assigneeTimer = setTimeout(() => {
    assigneeTimer = null
    void loadAssigneeOptions(query.trim() || undefined)
  }, SEARCH_DEBOUNCE_MS)
}

/** 下拉展开时取候选人（不在进页面时请求）：还没取过，或上次是按关键字搜索的结果（展开时输入框已清空）时，取不带关键字的全部 */
function onAssigneeVisible(open: boolean) {
  if (open && (assigneeOptions.value.length === 0 || assigneeKeyword)) void loadAssigneeOptions()
}

/** 把筛选栏条件应用到列表并回到第 1 页 */
function search(): Promise<void> {
  applied = { state: filters.state }
  if (filters.severity) applied.severity = filters.severity
  if (filters.type) applied.type = filters.type
  if (filters.productKey.trim()) applied.productKey = filters.productKey.trim()
  if (filters.deviceKey.trim()) applied.deviceKey = filters.deviceKey.trim()
  if (filters.range) {
    applied.from = filters.range[0].getTime()
    applied.to = filters.range[1].getTime()
  }
  if (filters.assignee) applied.assignee = filters.assignee
  return reload()
}

/** 按已应用的条件回到第 1 页查询，并同步快捷切换与 query */
function reload(): Promise<void> {
  quick.value = quickValue(applied.assignee)
  syncQuery()
  page.value = 1
  return load()
}

/** 只改已应用条件中的指派条件（筛选栏里未点「查询」的其他修改不生效）并重新查询 */
function applyAssignee(assignee: string): Promise<void> {
  filters.assignee = assignee
  const next: AlarmQuery = { ...applied }
  if (assignee) next.assignee = assignee
  else delete next.assignee
  applied = next
  return reload()
}

/** 把已应用的 assignee 同步到 query（只改 assignee，保留其他参数） */
function syncQuery() {
  const current = queryAssignee()
  const next = applied.assignee ?? ''
  if (current === next) return
  const query = { ...route.query }
  if (next) query.assignee = next
  else delete query.assignee
  void router.replace({ query })
}

/** 顶部快捷切换「全部 / 指派给我」：只改指派条件，其余沿用上次已应用的筛选 */
function onQuickChange(value: string | number | boolean | undefined) {
  void applyAssignee(value === 'me' ? 'me' : '')
}

// 从徽标或浏览器前进后退改变 query 时，按新的 assignee 重新查询
watch(
  () => route.query.assignee,
  () => {
    const next = queryAssignee()
    if (next === (applied.assignee ?? '')) return
    void applyAssignee(next)
  },
)

/** 清空筛选（状态回到默认「活跃与待确认」）并重新查询 */
function reset(): Promise<void> {
  Object.assign(filters, { state: 'OPEN_OR_UNACKED', severity: '', type: '', productKey: '', deviceKey: '', range: null, assignee: '' })
  return search()
}

/** 行能否确认：本行 canAck 且尚未确认 */
function ackable(row: AlarmView): boolean {
  return row.canAck && row.ackedAt === null
}

/** 行能否勾选做批量处理（确认 / 指派 / 关闭）：本行 canAck 且未关闭 */
function selectable(row: AlarmView): boolean {
  return row.canAck && row.state !== 'CLOSED'
}

/** 打开批量指派（勾选项，一次最多 100 条） */
function openAssign() {
  handleIds.value = selected.value.map((r) => r.id).slice(0, 100)
  assignVisible.value = true
}

/** 打开批量关闭（勾选项，一次最多 100 条） */
function openClose() {
  handleIds.value = selected.value.map((r) => r.id).slice(0, 100)
  closeVisible.value = true
}

/** 打开确认对话框（行内为单条，批量为勾选项；一次最多 100 条） */
function openAck(rows: AlarmView[]) {
  ackIds.value = rows.map((r) => r.id).slice(0, 100)
  ackVisible.value = true
}

/** 确认、指派或关闭完成后清除勾选并刷新当前页 */
async function onAcked() {
  selected.value = []
  await load()
}

function openDetail(row: AlarmView) {
  void router.push({ name: 'alarm-detail', params: { id: row.id } })
}

/** 导出 CSV：只用已应用的筛选；列表 total 超过上限时直接提示 */
function exportCsv() {
  const query: AlarmQuery = { ...applied }
  void runWithin(total.value, EXPORT_MAX_ROWS, () => exportAlarms(query))
}

const canConfigureRules = computed(() => router.hasRoute('alarm-rules') && canManageRule.value)

// 自动刷新：有勾选或确认对话框打开时跳过
const poller = createVisiblePoller(async () => {
  if (loaded.value && (selected.value.length > 0 || ackVisible.value || assignVisible.value || closeVisible.value)) return
  await load()
}, REFRESH_MS)
onMounted(() => poller.start())
onBeforeUnmount(() => {
  poller.dispose()
  if (assigneeTimer) clearTimeout(assigneeTimer)
})

defineExpose({ filters, search })
</script>

<template>
  <div>
    <PageHeader :title="$t('alarm.list.title')" :subtitle="$t('alarm.list.subtitle')">
      <template #actions>
        <template v-if="canAckAlarm && selected.length > 0">
          <el-button data-test="batch-ack" type="primary" :disabled="unackedSelected.length === 0" @click="openAck(unackedSelected)">
            {{ $t('alarm.list.batchAck', { n: unackedSelected.length }) }}
          </el-button>
          <el-button data-test="batch-assign" @click="openAssign">{{ $t('alarm.list.batchAssign', { n: selected.length }) }}</el-button>
          <el-button data-test="batch-close" @click="openClose">{{ $t('alarm.list.batchClose', { n: selected.length }) }}</el-button>
        </template>
        <el-button v-if="canReadAlarm" data-test="alarm-export" :icon="Download" :loading="exporting" :disabled="exporting" @click="exportCsv">
          {{ $t(exporting ? 'common.exporting' : 'common.exportCsv') }}
        </el-button>
        <el-button :icon="Refresh" :loading="loading" @click="load">{{ $t('common.refresh') }}</el-button>
      </template>
    </PageHeader>

    <div class="cd-panel">
      <el-radio-group v-model="quick" class="quick" data-test="assignee-quick" @change="onQuickChange">
        <el-radio-button value="">{{ $t('alarm.list.quickAll') }}</el-radio-button>
        <el-radio-button value="me">{{ $t('alarm.list.quickMine') }}</el-radio-button>
      </el-radio-group>
      <FilterBar @search="search" @reset="reset">
        <el-form-item :label="$t('common.status')">
          <el-select v-model="filters.state" class="filter-select" :class="{ wide: locale === 'en' }">
            <el-option v-for="o in STATE_FILTER_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('alarm.list.severity')">
          <el-select v-model="filters.severity" clearable :placeholder="$t('common.all')" class="filter-select short">
            <el-option :label="$t('alarm.severity.CRITICAL')" value="CRITICAL" />
            <el-option :label="$t('alarm.severity.MAJOR')" value="MAJOR" />
            <el-option :label="$t('alarm.severity.MINOR')" value="MINOR" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('alarm.list.ruleType')">
          <el-select v-model="filters.type" clearable :placeholder="$t('common.all')" class="filter-select short">
            <el-option v-for="(label, value) in RULE_TYPE_LABELS" :key="value" :label="label" :value="value" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('alarm.list.product')">
          <el-input v-model="filters.productKey" clearable :placeholder="$t('alarm.list.productKey')" class="filter-input" />
        </el-form-item>
        <el-form-item :label="$t('alarm.column.device')">
          <el-input v-model="filters.deviceKey" clearable :placeholder="$t('alarm.list.deviceKey')" class="filter-input" />
        </el-form-item>
        <el-form-item :label="$t('alarm.list.assignee')">
          <el-select
            v-model="filters.assignee"
            filterable
            remote
            :remote-method="searchAssignees"
            :loading="assigneeLoading"
            :placeholder="$t('common.all')"
            class="filter-select"
            data-test="assignee-filter"
            @visible-change="onAssigneeVisible"
          >
            <el-option :label="$t('common.all')" value="" />
            <el-option :label="$t('alarm.list.me')" value="me" />
            <el-option :label="$t('alarm.list.unassigned')" value="none" />
            <el-option v-for="u in assigneeOptions" :key="u.username" :label="userLabel(u)" :value="u.username" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('alarm.list.openedRange')">
          <el-date-picker v-model="filters.range" type="datetimerange" :range-separator="$t('alarm.list.rangeSeparator')" :start-placeholder="$t('alarm.list.rangeStart')" :end-placeholder="$t('alarm.list.rangeEnd')" class="filter-range" />
        </el-form-item>
      </FilterBar>

      <el-skeleton v-if="!loaded" :rows="5" animated />
      <template v-else>
        <el-table v-loading="loading" :data="items" row-key="id" @selection-change="selected = $event">
          <el-table-column v-if="canAckAlarm" type="selection" width="44" :selectable="selectable" />
          <el-table-column :label="$t('alarm.column.severity')" width="80">
            <template #default="{ row }"><AlarmSeverityTag :severity="row.severity" /></template>
          </el-table-column>
          <el-table-column :label="$t('common.status')" :width="locale === 'en' ? 130 : 100">
            <template #default="{ row }"><AlarmStateTag :state="row.state" /></template>
          </el-table-column>
          <el-table-column :label="$t('alarm.manualClose')" :width="locale === 'en' ? 140 : 90">
            <template #default="{ row }"><span data-test="manual-cell">{{ manuallyClosed(row) ? $t('common.yes') : '—' }}</span></template>
          </el-table-column>
          <el-table-column :label="$t('alarm.column.rule')" min-width="150">
            <template #default="{ row }">
              <router-link :to="{ name: 'alarm-detail', params: { id: row.id } }">{{ row.ruleName }}</router-link>
              <div class="cd-muted">{{ RULE_TYPE_LABELS[row.ruleType as AlarmRuleType] ?? row.ruleType }}</div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('alarm.column.device')" min-width="150">
            <template #default="{ row }">
              <router-link :to="{ name: 'device-detail', params: { deviceKey: row.deviceKey }, query: { tab: 'alarms' } }">{{ row.deviceName ?? row.deviceKey }}</router-link>
              <div class="cd-muted">{{ row.productName ?? row.productKey }}<template v-if="row.siteName"> · {{ row.siteName }}</template></div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('alarm.column.message')" min-width="220" show-overflow-tooltip>
            <template #default="{ row }">{{ row.openMessage ?? '—' }}</template>
          </el-table-column>
          <el-table-column :label="$t('alarm.column.openedAt')" width="120">
            <template #default="{ row }"><RelativeTime :value="row.openedAt" /></template>
          </el-table-column>
          <el-table-column :label="$t('alarm.column.recoveredAt')" width="120">
            <template #default="{ row }"><RelativeTime :value="row.recoveredAt" /></template>
          </el-table-column>
          <el-table-column :label="$t('alarm.column.assignee')" width="120" show-overflow-tooltip>
            <template #default="{ row }">
              <span data-test="assignee-cell">
                <template v-if="row.assignee">{{ row.assignee.displayName || row.assignee.username }}</template>
                <span v-else class="cd-muted">—</span>
              </span>
            </template>
          </el-table-column>
          <el-table-column :label="$t('alarm.column.ack')" :width="locale === 'en' ? 160 : 120">
            <template #default="{ row }">
              <template v-if="row.ackedAt">{{ row.ackedByName ?? $t('alarm.list.acked') }}</template>
              <span v-else class="cd-muted">{{ $t('alarm.list.unacked') }}</span>
            </template>
          </el-table-column>
          <el-table-column :label="$t('common.actions')" :width="locale === 'en' ? 190 : 130" fixed="right">
            <template #default="{ row }">
              <el-button v-if="canAckAlarm && ackable(row)" data-test="row-ack" link type="primary" @click="openAck([row])">{{ $t('alarm.list.ack') }}</el-button>
              <el-button data-test="detail" link type="primary" @click="openDetail(row)">{{ $t('common.detail') }}</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="failed" :description="$t('common.loadFailed')">
              <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
            </el-empty>
            <el-empty v-else :description="$t('alarm.list.empty')">
              <el-button v-if="canConfigureRules" data-test="empty-rules" type="primary" @click="router.push({ name: 'alarm-rules' })">{{ $t('alarm.list.configureRules') }}</el-button>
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

    <AckDialog v-model="ackVisible" :ids="ackIds" @acked="onAcked" />
    <AlarmAssignDialog v-if="assignVisible" v-model="assignVisible" :ids="handleIds" @done="onAcked" />
    <AlarmHandleDialog v-model="closeVisible" mode="close" :ids="handleIds" @done="onAcked" />
  </div>
</template>

<style scoped>
.quick {
  margin-bottom: var(--cd-space-3);
}
.filter-select {
  width: 140px;
}
.filter-select.wide {
  width: 220px;
}
.filter-select.short {
  width: 110px;
}
.filter-input {
  width: 150px;
}
.filter-range {
  width: 340px;
}
</style>
