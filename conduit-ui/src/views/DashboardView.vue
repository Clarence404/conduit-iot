<script setup lang="ts">
/**
 * 仪表盘查看页与编辑器（V0.6-A spec 5.5、5.6，路由 /dashboards/:id）：
 * - 头部：名称、范围标签、时间范围（5 个预设 + 自定义，跨度 1 分钟～30 天）、刷新间隔、手动刷新与最后刷新时间、「大屏」「编辑」「复制」「删除」；
 * - query 覆盖看板设置：?range=<预设> 或 ?from=&to=、?refresh=off|10s|30s|1m|5m（不保存；无效的 query 回退到看板设置）；改设置后同步到 query；
 * - 查看时网格只渲染；每个组件一张卡片，单个组件失败只影响它自己；取数见 useDashboardData（按刷新间隔、只在页面可见时轮询）；
 * - ?edit=1 进入编辑（与查看同一页，「编辑 / 完成」切换，只读身份不进入）：GridEditor 拖动 / 缩放、「添加组件」与组件「配置」用
 *   WidgetConfigDrawer、「整理」向上压紧、「看板设置」改名称 / 说明 / 范围 / 缺省时间范围与刷新间隔；
 * - 「保存」整体提交（PUT 必带范围，全租户显式写 {type:'TENANT'}；说明总是带上当前值），expectedVersion 取进入编辑时的版本，
 *   保存成功后以服务端返回的新版本继续编辑；409 DASHBOARD_VERSION_CONFLICT 时提示「看板已被 <更新人> 修改」，
 *   提供「重新加载（丢弃我的修改）」与「另存为副本」（以我的修改新建仪表盘）；布局错误（前端校验或 400 INVALID_LAYOUT 的 path）
 *   定位到 widgets[i] 对应的组件：提示「组件「标题」：…」并在网格中标红；
 * - 有未保存修改时离开本页或退出编辑先确认（路由守卫；关闭 / 刷新浏览器标签由 beforeunload 提示）；
 * - 「大屏」进入 /dashboards/:id/screen（带上时间范围与刷新间隔的 query）；
 * - 「编辑」「复制」「删除」按 dashboard.manage（enforce 看仪表盘行级 permissions，shadow 按角色）显示，只读身份隐藏；
 * - 仪表盘不存在或无权（404）显示「仪表盘不存在或无权查看」，其他加载失败显示「加载失败，重试」。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter, type LocationQueryRaw } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { CopyDocument, Delete, Edit, FullScreen, Plus, Refresh, Setting, Sort } from '@element-plus/icons-vue'
import { isAxiosError } from 'axios'
import {
  dashboardApi,
  type DashboardLayout,
  type DashboardRefresh,
  type DashboardSettings,
  type DashboardView,
  type DashboardWidget,
} from '@/api/dashboards'
import { problemCode, problemMessage, problemPath, versionConflict } from '@/api/errors'
import type { OrgRef } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { useBreadcrumb } from '@/composables/useBreadcrumb'
import { useDashboardData } from '@/composables/useDashboardData'
import { canManage, hasPermission } from '@/utils/permissions'
import { formatDateTime } from '@/utils/format'
import { rangeError } from '@/utils/historyRange'
import { dashboardScopeInput } from '@/utils/orgScope'
import {
  DEFAULT_RANGE,
  DEFAULT_REFRESH,
  MAX_WIDGETS,
  rangeLabel,
  RANGE_PRESETS,
  refreshLabel,
  REFRESH_OPTIONS,
  widgetTypeLabel,
  compact,
  effectiveRefresh,
  effectiveTimeRange,
  rangeToMs,
  refreshMs,
  validateLayout,
} from '@/utils/dashboardLayout'
import DashboardGrid from '@/components/dashboard/DashboardGrid.vue'
import GridEditor from '@/components/dashboard/GridEditor.vue'
import WidgetConfigDrawer from '@/components/dashboard/WidgetConfigDrawer.vue'
import WidgetView from '@/components/dashboard/WidgetView.vue'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'
import { confirmAction } from '@/utils/confirm'
import { useLocaleRef } from '@/i18n'

/** 当前界面语言：英文文案较长，列宽与标签宽度按它取值 */
const locale = useLocaleRef()

const props = defineProps<{ id: string }>()

const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const { setName } = useBreadcrumb()

const board = ref<DashboardView | null>(null)
const loading = ref(true)
/** 加载结果：notFound 为不存在或无权，failed 为其他错误 */
const state = ref<'ok' | 'notFound' | 'failed'>('ok')

/** 加载仪表盘 */
async function loadBoard() {
  loading.value = true
  try {
    board.value = await dashboardApi.get(Number(props.id))
    state.value = 'ok'
    setName(board.value.name)
  } catch (e) {
    board.value = null
    state.value = isAxiosError(e) && e.response?.status === 404 ? 'notFound' : 'failed'
  } finally {
    loading.value = false
  }
}

/** 能否管理本仪表盘：enforce 看行级 permissions，shadow 按角色 */
const canManageBoard = computed(() => {
  const b = board.value
  if (!b) return false
  return b.permissions ? b.permissions.includes('dashboard.manage') : canManage(auth.user, 'dashboard.manage')
})

/* ---------- 编辑草稿 ---------- */

/** 编辑中的整块内容：名称、说明、范围、设置与组件（保存时整体提交） */
interface Draft {
  boardId: number
  name: string
  description: string
  scope: OrgRef | null
  settings: DashboardSettings
  widgets: DashboardWidget[]
}

/** 是否处于编辑：?edit=1 且有管理权限（只读身份即使带 ?edit=1 也只查看） */
const editing = computed(() => route.query.edit === '1' && board.value !== null && canManageBoard.value)
const draft = ref<Draft | null>(null)
/** 进入编辑（或上次保存 / 重新加载）时的草稿快照，用于判断是否有未保存修改 */
const snapshot = ref('')
/** 进入编辑（或上次保存 / 重新加载）时的版本：保存时作为 expectedVersion */
const editVersion = ref(0)
const dirty = computed(() => draft.value !== null && JSON.stringify(draft.value) !== snapshot.value)

/** 看板范围视图转组织引用 */
function scopeRef(b: DashboardView): OrgRef {
  return b.scope.type === 'TENANT' || !b.scope.code ? { type: 'TENANT' } : { type: b.scope.type, code: b.scope.code }
}

/** 以看板当前内容开始（或重新开始）编辑 */
function startEdit(b: DashboardView) {
  const layout = b.layout
  draft.value = {
    boardId: b.id,
    name: b.name,
    description: b.description ?? '',
    scope: scopeRef(b),
    settings: { timeRange: { ...(layout?.settings?.timeRange ?? DEFAULT_RANGE) }, refresh: layout?.settings?.refresh ?? DEFAULT_REFRESH },
    // 布局是纯 JSON：深拷贝成与看板脱钩的草稿（board 是响应式代理，不能用 structuredClone）
    widgets: JSON.parse(JSON.stringify(layout?.widgets ?? [])) as DashboardWidget[],
  }
  snapshot.value = JSON.stringify(draft.value)
  editVersion.value = b.version
}

watch(
  () => [editing.value, board.value?.id] as const,
  ([on, id]) => {
    if (!on) {
      draft.value = null
      return
    }
    if (board.value && (!draft.value || draft.value.boardId !== id)) startEdit(board.value)
  },
  { immediate: true },
)

const settings = computed(() => (editing.value && draft.value ? draft.value.settings : board.value?.layout?.settings))
const widgets = computed<DashboardWidget[]>(() => (editing.value && draft.value ? draft.value.widgets : (board.value?.layout?.widgets ?? [])))

/* ---------- 时间范围与刷新 ---------- */

/** 生效的时间范围（query 覆盖看板设置）与刷新间隔 */
const effective = computed(() => effectiveTimeRange(settings.value, route.query))
const refresh = computed<DashboardRefresh>(() => effectiveRefresh(settings.value, route.query))
/** 时间范围下拉的值：预设或 custom */
const rangeKey = computed(() => ('preset' in effective.value.range ? effective.value.range.preset : 'custom'))
/** 自定义范围的日期选择值 */
const customRange = ref<[Date, Date] | null>(null)
watch(
  effective,
  (e) => {
    customRange.value = 'preset' in e.range ? null : [new Date(e.range.from), new Date(e.range.to)]
  },
  { immediate: true },
)

const { latest, tables, lastRefreshedAt, round, refreshNow } = useDashboardData(widgets, refresh)

/** 只改 query 中的覆盖项，其余 query 原样保留（不保存到看板） */
function replaceQuery(patch: LocationQueryRaw) {
  const query: LocationQueryRaw = { ...route.query, ...patch }
  for (const k of Object.keys(query)) if (query[k] === undefined) delete query[k]
  void router.replace({ query })
}

/** 选择时间范围：预设写 ?range=；custom 只展开日期选择，选定后再写 ?from=&to= */
function applyRange(key: string) {
  if (key === 'custom') {
    const { from, to } = rangeToMs(effective.value.range, Date.now())
    customRange.value = [new Date(from), new Date(to)]
    return
  }
  replaceQuery({ range: key, from: undefined, to: undefined })
}

/** 自定义范围选定：校验跨度后写 query */
function applyCustom(v: [Date, Date] | null) {
  if (!v) return
  const range = { from: v[0].getTime(), to: v[1].getTime() }
  const error = rangeError(range)
  if (error) {
    ElMessage.error(error)
    return
  }
  replaceQuery({ range: undefined, from: String(range.from), to: String(range.to) })
}

/** 选择刷新间隔：写 ?refresh= */
function applyRefresh(r: string) {
  replaceQuery({ refresh: r })
}

/** 下拉里选了 custom 但还没选日期时，保持显示 custom */
const pickingCustom = ref(false)
const rangeSelect = computed({
  get: () => (pickingCustom.value ? 'custom' : rangeKey.value),
  set: (k: string) => {
    pickingCustom.value = k === 'custom'
    applyRange(k)
  },
})
watch(rangeKey, () => {
  pickingCustom.value = false
})

/** 范围标签：编辑中按草稿的范围（与看板原范围相同时用看板返回的名称，改过的只有编码） */
const scopeLabel = computed(() => {
  const b = board.value
  if (!b) return ''
  const s: OrgRef | null = editing.value && draft.value ? draft.value.scope : scopeRef(b)
  if (!s || s.type === 'TENANT') return t('org.tenantWide')
  const name = s.type === b.scope.type && s.code === b.scope.code ? b.scope.name : null
  return t(s.type === 'PROJECT' ? 'dashboard.scopeProject' : 'dashboard.scopeSite', { name: name ?? s.code ?? '' })
})

/** 看板刷新间隔毫秒（LINE 按 max(refresh, 1m) 节流用） */
const refreshInterval = computed(() => refreshMs(refresh.value))

/* ---------- 查看页操作 ---------- */

/** 时间范围与刷新间隔的 query（进入大屏、另存副本后保留） */
function viewQuery(): Record<string, string> {
  const query: Record<string, string> = {}
  for (const k of ['range', 'from', 'to', 'refresh']) {
    const v = route.query[k]
    if (typeof v === 'string') query[k] = v
  }
  return query
}

function edit() {
  replaceQuery({ edit: '1' })
}

/** 完成编辑：去掉 ?edit=1（有未保存修改时由路由守卫确认） */
function finishEdit() {
  replaceQuery({ edit: undefined })
}

function openScreen() {
  void router.push({ name: 'dashboard-screen', params: { id: props.id }, query: viewQuery() })
}

async function copy() {
  if (!board.value) return
  try {
    const created = await dashboardApi.copy(board.value.id)
    ElMessage.success(t('dashboard.copied', { name: created.name }))
    await router.push({ name: 'dashboard-view', params: { id: created.id } })
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

async function remove() {
  if (!board.value) return
  try {
    await confirmAction(t('dashboard.deleteConfirm', { name: board.value.name }), t('dashboard.deleteTitle'), { type: 'warning', confirmButtonText: t('common.delete') })
  } catch {
    return
  }
  try {
    await dashboardApi.remove(board.value.id)
    ElMessage.success(t('common.deleted'))
    await router.push({ name: 'dashboards' })
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/* ---------- 编辑操作 ---------- */

const drawerVisible = ref(false)
/** 抽屉中正在配置的组件；null 为新增 */
const drawerWidget = ref<DashboardWidget | null>(null)

function openAdd() {
  if (!draft.value) return
  if (draft.value.widgets.length >= MAX_WIDGETS) {
    ElMessage.warning(t('dashboard.maxWidgets', { max: MAX_WIDGETS }))
    return
  }
  drawerWidget.value = null
  drawerVisible.value = true
}

function openConfigure(id: string) {
  drawerWidget.value = draft.value?.widgets.find((w) => w.id === id) ?? null
  if (drawerWidget.value) drawerVisible.value = true
}

/** 抽屉保存：已有组件按 id 替换，新组件追加 */
function onWidgetSaved(w: DashboardWidget) {
  if (!draft.value) return
  const i = draft.value.widgets.findIndex((x) => x.id === w.id)
  if (i >= 0) draft.value.widgets.splice(i, 1, w)
  else draft.value.widgets.push(w)
}

/** 删除组件（确认后）；从抽屉或组件标题栏发起 */
async function removeWidget(id: string) {
  const w = draft.value?.widgets.find((x) => x.id === id)
  if (!w || !draft.value) return
  try {
    await confirmAction(t('dashboard.deleteWidgetConfirm', { title: w.title || id }), t('dashboard.deleteWidgetTitle'), { type: 'warning', confirmButtonText: t('common.delete') })
  } catch {
    return
  }
  draft.value.widgets = draft.value.widgets.filter((x) => x.id !== id)
  drawerVisible.value = false
}

/** 整理：把组件向上压紧 */
function compactWidgets() {
  if (draft.value) draft.value.widgets = compact(draft.value.widgets)
}

/** 看板设置对话框 */
const settingsVisible = ref(false)
const settingsForm = reactive<{ name: string; description: string; scope: OrgRef | null; range: string; refresh: DashboardRefresh }>({
  name: '',
  description: '',
  scope: null,
  range: '24h',
  refresh: DEFAULT_REFRESH,
})
const settingsError = ref('')
/** 能否设为全租户范围：租户级 dashboard.manage（shadow 为租户管理员），同新建对话框 */
const canTenantScope = computed(() => hasPermission(auth.user, 'dashboard.manage', true))

function openSettings() {
  const d = draft.value
  if (!d) return
  Object.assign(settingsForm, {
    name: d.name,
    description: d.description,
    scope: d.scope,
    range: 'preset' in d.settings.timeRange ? d.settings.timeRange.preset : 'custom',
    refresh: d.settings.refresh,
  })
  settingsError.value = ''
  settingsVisible.value = true
}

/** 应用看板设置到草稿（保存时才提交） */
function applySettings() {
  const d = draft.value
  if (!d) return
  const name = settingsForm.name.trim()
  if (!name || [...name].length > 64) {
    settingsError.value = t('dashboard.nameLength')
    return
  }
  if ([...settingsForm.description.trim()].length > 256) {
    settingsError.value = t('dashboard.descriptionLength')
    return
  }
  // 租户级管理者清空范围 = 全租户；其他人必须选项目或站点（原本就是全租户的保留）
  const scope: OrgRef | null = settingsForm.scope ?? (canTenantScope.value ? { type: 'TENANT' } : null)
  if (!scope || (scope.type === 'TENANT' && !canTenantScope.value && d.scope?.type !== 'TENANT')) {
    settingsError.value = t('dashboard.chooseScope')
    return
  }
  d.name = name
  d.description = settingsForm.description.trim()
  d.scope = scope
  if (settingsForm.range !== 'custom') d.settings.timeRange = { preset: settingsForm.range as (typeof RANGE_PRESETS)[number] }
  d.settings.refresh = settingsForm.refresh
  settingsVisible.value = false
}

/** 草稿转布局 */
function draftLayout(d: Draft): DashboardLayout {
  return { schema: 1, settings: { ...d.settings }, widgets: d.widgets }
}

const saving = ref(false)
/** 保存时布局校验出错的组件 id（GridEditor 标红）；布局再有改动即清除 */
const errorWidgetId = ref<string | null>(null)
watch(
  () => draft.value?.widgets,
  () => {
    errorWidgetId.value = null
  },
  { deep: true },
)

/**
 * 把带 JSON 路径的布局错误定位到组件：路径以 widgets[i] 开头时，按提交时的组件顺序取第 i 个，
 * 返回「组件「标题」：说明」并记下该组件（标红）；不是组件路径时为 null，由调用方按原样提示。
 */
function widgetError(path: string | null, message: string, submitted: DashboardWidget[]): string | null {
  const m = path ? /^widgets\[(\d+)\]/.exec(path) : null
  const w = m ? submitted[Number(m[1])] : undefined
  if (!w) return null
  errorWidgetId.value = w.id
  return t('dashboard.widgetError', { title: w.title || widgetTypeLabel(w.type), message })
}
/** 版本冲突：当前更新人；非 null 时显示冲突对话框 */
const conflict = ref<{ updatedByName: string | null } | null>(null)

/** 保存：先按服务端同一规则校验布局，再整体提交（expectedVersion 取进入编辑时的版本） */
async function save() {
  const d = draft.value
  if (!d || saving.value) return
  const layout = draftLayout(d)
  const error = validateLayout(layout)
  if (error) {
    // 前端校验的说明以 JSON 路径开头（如「widgets[2].w 须为 2～24 的整数」）
    const path = /^\S+/.exec(error)?.[0] ?? null
    ElMessage.error(widgetError(path, error.slice(path?.length ?? 0).trim() || error, layout.widgets) ?? t('dashboard.invalidLayout', { error }))
    return
  }
  saving.value = true
  try {
    const updated = await dashboardApi.update(d.boardId, {
      name: d.name,
      description: d.description || null,
      scope: dashboardScopeInput(d.scope),
      layout,
      expectedVersion: editVersion.value,
    })
    board.value = updated
    setName(updated.name)
    startEdit(updated)
    ElMessage.success(t('common.saved'))
  } catch (e) {
    const c = versionConflict(e)
    if (c) {
      conflict.value = { updatedByName: c.updatedByName }
      return
    }
    const path = problemCode(e) === 'INVALID_LAYOUT' ? problemPath(e) : null
    const message = problemMessage(e)
    ElMessage.error(widgetError(path, message, layout.widgets) ?? (path ? t('dashboard.withPath', { message, path }) : message))
  } finally {
    saving.value = false
  }
}

/** 冲突后重新加载：丢弃我的修改，以最新版本继续编辑 */
async function reloadAfterConflict() {
  conflict.value = null
  await loadBoard()
  if (board.value && editing.value) startEdit(board.value)
}

/** 冲突后另存为副本：以我的修改（名称、说明、范围、布局）新建仪表盘并打开它 */
async function saveAsCopy() {
  const d = draft.value
  if (!d) return
  let name: string
  try {
    const r = await ElMessageBox.prompt(t('dashboard.copyNamePrompt'), t('dashboard.saveAsCopy'), {
      inputValue: t('dashboard.copyName', { name: d.name }).slice(0, 64),
      inputValidator: (v: string) => (v.trim() && [...v.trim()].length <= 64 ? true : t('dashboard.nameLength')),
      confirmButtonText: t('common.save'),
      cancelButtonText: t('common.cancel'),
    })
    name = r.value.trim()
  } catch {
    return
  }
  try {
    const created = await dashboardApi.create({ name, description: d.description || null, scope: dashboardScopeInput(d.scope), layout: draftLayout(d) })
    conflict.value = null
    // 修改已另存：本页不再算未保存
    snapshot.value = JSON.stringify(d)
    ElMessage.success(t('dashboard.savedAs', { name: created.name }))
    await router.push({ name: 'dashboard-view', params: { id: created.id }, query: viewQuery() })
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/* ---------- 离开确认 ---------- */

/** 离开本页或退出编辑时，有未保存修改先确认；仍在本页编辑（只改时间范围等 query）不打扰 */
const removeLeaveGuard = router.beforeEach(async (to, from) => {
  if (!dirty.value || from.name !== 'dashboard-view' || String(from.params.id) !== props.id) return true
  if (to.name === 'dashboard-view' && String(to.params.id) === props.id && to.query.edit === '1') return true
  try {
    await confirmAction(t('dashboard.unsavedMessage'), t('dashboard.unsavedTitle'), { type: 'warning', confirmButtonText: t('dashboard.leave'), cancelButtonText: t('dashboard.keepEditing') })
    return true
  } catch {
    return false
  }
})

/** 关闭或刷新浏览器标签：有未保存修改时由浏览器提示 */
function onBeforeUnload(e: BeforeUnloadEvent) {
  if (!dirty.value) return
  e.preventDefault()
  e.returnValue = ''
}

watch(() => props.id, () => void loadBoard())
onMounted(() => {
  window.addEventListener('beforeunload', onBeforeUnload)
  void loadBoard()
})
onBeforeUnmount(() => {
  removeLeaveGuard()
  window.removeEventListener('beforeunload', onBeforeUnload)
})

defineExpose({ rangeKey, refresh, applyRange, applyRefresh, dirty })
</script>

<template>
  <div class="dashboard-view">
    <el-skeleton v-if="loading && !board" :rows="6" animated />
    <el-empty v-else-if="state === 'notFound'" :description="$t('dashboard.notFound')">
      <el-button type="primary" @click="router.push({ name: 'dashboards' })">{{ $t('dashboard.backToList') }}</el-button>
    </el-empty>
    <el-empty v-else-if="state === 'failed'" :description="$t('dashboard.loadFailedRetry')">
      <el-button type="primary" @click="loadBoard">{{ $t('common.retry') }}</el-button>
    </el-empty>
    <template v-else-if="board">
      <div class="head">
        <div class="title">
          <h2 data-test="board-name">{{ editing && draft ? draft.name : board.name }}</h2>
          <el-tag data-test="board-scope" type="info" disable-transitions>{{ scopeLabel }}</el-tag>
          <el-tag v-if="editing" type="warning" disable-transitions>{{ dirty ? $t('dashboard.editingDirty') : $t('dashboard.editing') }}</el-tag>
        </div>
        <div class="tools">
          <el-select v-model="rangeSelect" class="range-select" data-test="range-select">
            <el-option v-for="p in RANGE_PRESETS" :key="p" :label="rangeLabel(p)" :value="p" />
            <el-option :label="$t('dashboard.custom')" value="custom" />
          </el-select>
          <el-date-picker
            v-if="rangeSelect === 'custom'"
            v-model="customRange"
            type="datetimerange"
            :range-separator="$t('dashboard.rangeSeparator')"
            :start-placeholder="$t('dashboard.start')"
            :end-placeholder="$t('dashboard.end')"
            class="custom-range"
            @change="applyCustom"
          />
          <el-select :model-value="refresh" class="refresh-select" data-test="refresh-select" @update:model-value="applyRefresh">
            <el-option v-for="r in REFRESH_OPTIONS" :key="r" :label="refreshLabel(r)" :value="r" />
          </el-select>
          <el-button :icon="Refresh" data-test="refresh-now" @click="refreshNow">{{ $t('dashboard.refresh') }}</el-button>
          <span class="cd-muted refreshed">{{ lastRefreshedAt ? $t('dashboard.updatedAt', { time: formatDateTime(lastRefreshedAt) }) : '' }}</span>
          <template v-if="editing">
            <el-button data-test="add-widget" :icon="Plus" :disabled="(draft?.widgets.length ?? 0) >= MAX_WIDGETS" @click="openAdd">{{ $t('dashboard.addWidget') }}</el-button>
            <el-button data-test="compact" :icon="Sort" @click="compactWidgets">{{ $t('dashboard.compact') }}</el-button>
            <el-button data-test="board-settings" :icon="Setting" @click="openSettings">{{ $t('dashboard.settings') }}</el-button>
            <el-button data-test="save" type="primary" :loading="saving" :disabled="!dirty" @click="save">{{ $t('common.save') }}</el-button>
            <el-button data-test="finish" @click="finishEdit">{{ $t('dashboard.finish') }}</el-button>
          </template>
          <template v-else>
            <el-button data-test="screen" :icon="FullScreen" @click="openScreen">{{ $t('dashboard.screen') }}</el-button>
            <template v-if="canManageBoard">
              <el-button data-test="edit" type="primary" :icon="Edit" @click="edit">{{ $t('common.edit') }}</el-button>
              <el-button data-test="copy" :icon="CopyDocument" @click="copy">{{ $t('common.copy') }}</el-button>
              <el-button data-test="delete" type="danger" plain :icon="Delete" @click="remove">{{ $t('common.delete') }}</el-button>
            </template>
          </template>
        </div>
      </div>
      <p v-if="editing && draft ? draft.description : board.description" class="cd-muted description">
        {{ editing && draft ? draft.description : board.description }}
      </p>

      <template v-if="editing && draft">
        <el-empty v-if="draft.widgets.length === 0" :image-size="64" :description="$t('dashboard.emptyEditing')" />
        <GridEditor :widgets="draft.widgets" :error-id="errorWidgetId" @update:widgets="draft.widgets = $event" @configure="openConfigure" @remove="removeWidget">
          <template #default="{ widget: w }">
            <WidgetView :widget="w" :latest="latest" :tables="tables" :round="round" :range="effective.range" :refresh-ms="refreshInterval" @retry="refreshNow" />
          </template>
        </GridEditor>
        <WidgetConfigDrawer
          v-model="drawerVisible"
          :widget="drawerWidget"
          :widgets="draft.widgets"
          :range="effective.range"
          @save="onWidgetSaved"
          @remove="removeWidget"
        />
      </template>
      <template v-else>
        <el-empty v-if="widgets.length === 0" :description="$t('dashboard.emptyBoard')">
          <el-button v-if="canManageBoard" type="primary" @click="edit">{{ $t('dashboard.editAndAdd') }}</el-button>
        </el-empty>
        <DashboardGrid v-else :widgets="widgets">
          <template #default="{ widget: w }">
            <WidgetView :widget="w" :latest="latest" :tables="tables" :round="round" :range="effective.range" :refresh-ms="refreshInterval" @retry="refreshNow" />
          </template>
        </DashboardGrid>
      </template>
    </template>

    <el-dialog v-model="settingsVisible" :title="$t('dashboard.settings')" width="520px" append-to-body>
      <el-form :label-width="locale === 'en' ? '140px' : '96px'" @submit.prevent="applySettings">
        <el-form-item :label="$t('common.name')" required>
          <el-input v-model="settingsForm.name" maxlength="64" show-word-limit data-test="settings-name" />
        </el-form-item>
        <el-form-item :label="$t('dashboard.description')">
          <el-input v-model="settingsForm.description" type="textarea" :rows="2" maxlength="256" show-word-limit />
        </el-form-item>
        <el-form-item :label="$t('dashboard.scope')">
          <OrgTreeSelect
            v-model="settingsForm.scope"
            :levels="['PROJECT', 'SITE']"
            :allow-tenant="canTenantScope || draft?.scope?.type === 'TENANT'"
            :placeholder="canTenantScope ? $t('dashboard.tenantPlaceholder') : $t('dashboard.selectProjectSite')"
          />
          <div class="cd-muted hint">{{ canTenantScope ? $t('dashboard.settingsTenantHint') : $t('dashboard.scopeHint') }}</div>
        </el-form-item>
        <el-form-item :label="$t('dashboard.defaultRange')">
          <el-select v-model="settingsForm.range" class="range-select">
            <el-option v-for="p in RANGE_PRESETS" :key="p" :label="rangeLabel(p)" :value="p" />
            <el-option v-if="settingsForm.range === 'custom'" :label="$t('dashboard.customKeep')" value="custom" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('dashboard.defaultRefresh')">
          <el-select v-model="settingsForm.refresh" class="refresh-select">
            <el-option v-for="r in REFRESH_OPTIONS" :key="r" :label="refreshLabel(r)" :value="r" />
          </el-select>
        </el-form-item>
        <el-alert v-if="settingsError" :title="settingsError" type="error" :closable="false" show-icon />
      </el-form>
      <template #footer>
        <el-button @click="settingsVisible = false">{{ $t('common.cancel') }}</el-button>
        <el-button type="primary" data-test="settings-apply" @click="applySettings">{{ $t('common.confirm') }}</el-button>
      </template>
    </el-dialog>

    <el-dialog :model-value="conflict !== null" :title="$t('dashboard.conflictTitle')" width="460px" append-to-body :close-on-click-modal="false" @update:model-value="conflict = null">
      <p data-test="conflict-message">{{ $t('dashboard.conflictMessage', { name: conflict?.updatedByName ?? $t('dashboard.someoneElse') }) }}</p>
      <template #footer>
        <el-button @click="conflict = null">{{ $t('common.cancel') }}</el-button>
        <el-button data-test="conflict-copy" @click="saveAsCopy">{{ $t('dashboard.saveAsCopy') }}</el-button>
        <el-button data-test="conflict-reload" type="danger" @click="reloadAfterConflict">{{ $t('dashboard.reload') }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-3);
  margin-bottom: var(--cd-space-3);
}
.title {
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
  min-width: 0;
}
.title h2 {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.tools {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-2);
}
.tools .el-button + .el-button {
  margin-left: 0;
}
.range-select {
  width: 140px;
}
.refresh-select {
  width: 170px;
}
.custom-range {
  width: 340px;
}
.refreshed {
  font-size: 12px;
}
.description {
  margin: calc(-1 * var(--cd-space-2)) 0 var(--cd-space-3);
  font-size: 13px;
}
.hint {
  font-size: 12px;
  line-height: 1.5;
}
</style>
