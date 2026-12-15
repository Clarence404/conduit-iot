<script setup lang="ts">
/**
 * 仪表盘查看页（V0.6-A spec 5.5、5.6，路由 /dashboards/:id）：
 * - 头部：名称、范围标签、时间范围（5 个预设 + 自定义，跨度 1 分钟～30 天）、刷新间隔、手动刷新与最后刷新时间、「编辑」「复制」「删除」；
 * - query 覆盖看板设置：?range=<预设> 或 ?from=&to=、?refresh=off|10s|30s|1m|5m（不保存；无效的 query 回退到看板设置）；改设置后同步到 query；
 * - 网格只渲染、不带拖动（编辑器另做，「编辑」进入 ?edit=1）；每个组件一张卡片，单个组件失败只影响它自己；
 * - 取数见 useDashboardData：按刷新间隔、只在页面可见时轮询，上一轮未完成不发下一轮；
 * - 「编辑」「复制」「删除」按 dashboard.manage（enforce 看仪表盘行级 permissions，shadow 按角色）显示，只读身份隐藏；
 * - 仪表盘不存在或无权（404）显示「仪表盘不存在或无权查看」，其他加载失败显示「加载失败，重试」。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter, type LocationQueryRaw } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { CopyDocument, Delete, Edit, Refresh } from '@element-plus/icons-vue'
import { isAxiosError } from 'axios'
import { dashboardApi, type DashboardRefresh, type DashboardView, type DashboardWidget } from '@/api/dashboards'
import { problemMessage } from '@/api/errors'
import { useAuthStore } from '@/stores/auth'
import { useBreadcrumb } from '@/composables/useBreadcrumb'
import { useDashboardData } from '@/composables/useDashboardData'
import { canManage } from '@/utils/permissions'
import { formatDateTime } from '@/utils/format'
import { rangeError } from '@/utils/historyRange'
import {
  RANGE_LABELS,
  RANGE_PRESETS,
  REFRESH_LABELS,
  REFRESH_OPTIONS,
  effectiveRefresh,
  effectiveTimeRange,
  rangeToMs,
  refreshMs,
} from '@/utils/dashboardLayout'
import DashboardGrid from '@/components/dashboard/DashboardGrid.vue'
import ValueWidget from '@/components/dashboard/widgets/ValueWidget.vue'
import GaugeWidget from '@/components/dashboard/widgets/GaugeWidget.vue'
import LineWidget from '@/components/dashboard/widgets/LineWidget.vue'
import BarWidget from '@/components/dashboard/widgets/BarWidget.vue'
import DeviceStatusWidget from '@/components/dashboard/widgets/DeviceStatusWidget.vue'
import DeviceTableWidget from '@/components/dashboard/widgets/DeviceTableWidget.vue'
import AlarmListWidget from '@/components/dashboard/widgets/AlarmListWidget.vue'
import TextWidget from '@/components/dashboard/widgets/TextWidget.vue'

const props = defineProps<{ id: string }>()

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

const settings = computed(() => board.value?.layout?.settings)
const widgets = computed<DashboardWidget[]>(() => board.value?.layout?.widgets ?? [])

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

/** 能否管理本仪表盘：enforce 看行级 permissions，shadow 按角色 */
const canManageBoard = computed(() => {
  const b = board.value
  if (!b) return false
  return b.permissions ? b.permissions.includes('dashboard.manage') : canManage(auth.user, 'dashboard.manage')
})

/** 范围标签 */
const scopeLabel = computed(() => {
  const s = board.value?.scope
  if (!s || s.type === 'TENANT') return '全租户'
  return `${s.type === 'PROJECT' ? '项目' : '站点'}：${s.name ?? s.code ?? ''}`
})

function edit() {
  replaceQuery({ edit: '1' })
}

async function copy() {
  if (!board.value) return
  try {
    const created = await dashboardApi.copy(board.value.id)
    ElMessage.success(`已复制为「${created.name}」`)
    await router.push({ name: 'dashboard-view', params: { id: created.id } })
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

async function remove() {
  if (!board.value) return
  try {
    await ElMessageBox.confirm(`删除仪表盘「${board.value.name}」？删除后不可恢复。`, '删除仪表盘', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch {
    return
  }
  try {
    await dashboardApi.remove(board.value.id)
    ElMessage.success('已删除')
    await router.push({ name: 'dashboards' })
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/** 看板刷新间隔毫秒（LINE 按 max(refresh, 1m) 节流用） */
const refreshInterval = computed(() => refreshMs(refresh.value))

watch(() => props.id, () => void loadBoard())
onMounted(() => void loadBoard())

defineExpose({ rangeKey, refresh, applyRange, applyRefresh })
</script>

<template>
  <div class="dashboard-view">
    <el-skeleton v-if="loading && !board" :rows="6" animated />
    <el-empty v-else-if="state === 'notFound'" description="仪表盘不存在或无权查看">
      <el-button type="primary" @click="router.push({ name: 'dashboards' })">返回仪表盘列表</el-button>
    </el-empty>
    <el-empty v-else-if="state === 'failed'" description="加载失败，重试">
      <el-button type="primary" @click="loadBoard">重试</el-button>
    </el-empty>
    <template v-else-if="board">
      <div class="head">
        <div class="title">
          <h2 data-test="board-name">{{ board.name }}</h2>
          <el-tag data-test="board-scope" type="info" disable-transitions>{{ scopeLabel }}</el-tag>
        </div>
        <div class="tools">
          <el-select v-model="rangeSelect" class="range-select" data-test="range-select">
            <el-option v-for="p in RANGE_PRESETS" :key="p" :label="RANGE_LABELS[p]" :value="p" />
            <el-option label="自定义" value="custom" />
          </el-select>
          <el-date-picker
            v-if="rangeSelect === 'custom'"
            v-model="customRange"
            type="datetimerange"
            range-separator="至"
            start-placeholder="开始"
            end-placeholder="结束"
            class="custom-range"
            @change="applyCustom"
          />
          <el-select :model-value="refresh" class="refresh-select" data-test="refresh-select" @update:model-value="applyRefresh">
            <el-option v-for="r in REFRESH_OPTIONS" :key="r" :label="REFRESH_LABELS[r]" :value="r" />
          </el-select>
          <el-button :icon="Refresh" data-test="refresh-now" @click="refreshNow">刷新</el-button>
          <span class="cd-muted refreshed">{{ lastRefreshedAt ? `更新于 ${formatDateTime(lastRefreshedAt)}` : '' }}</span>
          <template v-if="canManageBoard">
            <el-button data-test="edit" type="primary" :icon="Edit" @click="edit">编辑</el-button>
            <el-button data-test="copy" :icon="CopyDocument" @click="copy">复制</el-button>
            <el-button data-test="delete" type="danger" plain :icon="Delete" @click="remove">删除</el-button>
          </template>
        </div>
      </div>
      <p v-if="board.description" class="cd-muted description">{{ board.description }}</p>

      <el-empty v-if="widgets.length === 0" description="这个仪表盘还没有组件">
        <el-button v-if="canManageBoard" type="primary" @click="edit">编辑并添加组件</el-button>
      </el-empty>
      <DashboardGrid v-else :widgets="widgets">
        <template #default="{ widget: w }">
          <ValueWidget v-if="w.type === 'VALUE'" :title="w.title" :config="w.config" :latest="latest.get(w.config.deviceKey)" @retry="refreshNow" />
          <GaugeWidget v-else-if="w.type === 'GAUGE'" :title="w.title" :config="w.config" :latest="latest.get(w.config.deviceKey)" @retry="refreshNow" />
          <LineWidget v-else-if="w.type === 'LINE'" :title="w.title" :config="w.config" :range="effective.range" :round="round" :refresh-ms="refreshInterval" />
          <BarWidget v-else-if="w.type === 'BAR'" :title="w.title" :config="w.config" :latest="latest" @retry="refreshNow" />
          <DeviceStatusWidget v-else-if="w.type === 'DEVICE_STATUS'" :title="w.title" :config="w.config" :round="round" />
          <DeviceTableWidget v-else-if="w.type === 'DEVICE_TABLE'" :title="w.title" :config="w.config" :table="tables.get(w.id)" :latest="latest" @retry="refreshNow" />
          <AlarmListWidget v-else-if="w.type === 'ALARM_LIST'" :title="w.title" :config="w.config" :round="round" />
          <TextWidget v-else-if="w.type === 'TEXT'" :title="w.title" :config="w.config" />
        </template>
      </DashboardGrid>
    </template>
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
  width: 130px;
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
</style>
