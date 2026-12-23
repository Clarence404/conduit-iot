<script setup lang="ts">
/**
 * 仪表盘大屏模式（V0.6-A spec 5.6，路由 /dashboards/:id/screen，放在 AppLayout 之外，没有侧栏与顶栏）：
 * - 进入时请求浏览器全屏（Fullscreen API），浏览器拒绝或不支持时仍以整页显示；
 * - 强制深色：进入时给 <html> 加 dark 类（经 applyTheme，图表随之按深色重建），离开时恢复进入前的设置；
 * - 按 1920 × 1080 设计宽高等比缩放（transform: scale，非 16:9 留黑边，见 utils/screenScale），网格行高随之缩放；
 * - 顶部：看板名称、时钟（浏览器本地时间，每秒更新；中文 YYYY-MM-DD HH:mm:ss，英文按 Intl）、最后刷新时间与「退出」；
 * - 按 Esc、点「退出」，或在全屏中按 Esc 让浏览器退出全屏，都回到查看页（带上时间范围与刷新间隔的 query）；
 * - 不论以哪种方式离开（含浏览器后退与其他路由切换），都在 onBeforeUnmount 中恢复主题并退出全屏（Review Focus 3）；
 *   全屏请求在离开之后才被批准时，批准后立即退出；
 * - 刷新规则同查看页：按看板刷新间隔（可被 ?refresh= 覆盖），只在页面可见时轮询。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { isAxiosError } from 'axios'
import { dashboardApi, type DashboardRefresh, type DashboardView, type DashboardWidget } from '@/api/dashboards'
import { useDashboardData } from '@/composables/useDashboardData'
import { applyTheme } from '@/composables/useTheme'
import { formatDateTime } from '@/utils/format'
import { currentLocale, intlLocale } from '@/i18n'
import { effectiveRefresh, effectiveTimeRange, refreshMs } from '@/utils/dashboardLayout'
import { SCREEN_HEIGHT, SCREEN_WIDTH, screenScale } from '@/utils/screenScale'
import DashboardGrid from '@/components/dashboard/DashboardGrid.vue'
import WidgetView from '@/components/dashboard/WidgetView.vue'

const props = defineProps<{ id: string }>()

const route = useRoute()
const router = useRouter()

const board = ref<DashboardView | null>(null)
const state = ref<'loading' | 'ok' | 'notFound' | 'failed'>('loading')

/** 加载仪表盘 */
async function loadBoard() {
  try {
    board.value = await dashboardApi.get(Number(props.id))
    state.value = 'ok'
  } catch (e) {
    board.value = null
    state.value = isAxiosError(e) && e.response?.status === 404 ? 'notFound' : 'failed'
  }
}

const settings = computed(() => board.value?.layout?.settings)
const widgets = computed<DashboardWidget[]>(() => board.value?.layout?.widgets ?? [])
const range = computed(() => effectiveTimeRange(settings.value, route.query).range)
const refresh = computed<DashboardRefresh>(() => effectiveRefresh(settings.value, route.query))
const refreshInterval = computed(() => refreshMs(refresh.value))
const { latest, tables, lastRefreshedAt, round, refreshNow } = useDashboardData(widgets, refresh)

/* ---------- 时钟与缩放 ---------- */

const now = ref(Date.now())
/** 时钟：中文沿用 YYYY-MM-DD HH:mm:ss，英文按 Intl 的语言习惯（英文月份、AM / PM） */
const clockText = computed(() =>
  currentLocale() === 'en'
    ? new Intl.DateTimeFormat(intlLocale(), { dateStyle: 'medium', timeStyle: 'medium' }).format(now.value)
    : formatDateTime(now.value),
)
let clock: ReturnType<typeof setInterval> | null = null

const viewport = ref({ w: window.innerWidth, h: window.innerHeight })
const layout = computed(() => screenScale(viewport.value.w, viewport.value.h))
const stageStyle = computed(() => ({
  width: `${SCREEN_WIDTH}px`,
  height: `${SCREEN_HEIGHT}px`,
  transform: `translate(${layout.value.offsetX}px, ${layout.value.offsetY}px) scale(${layout.value.scale})`,
}))

function onResize() {
  viewport.value = { w: window.innerWidth, h: window.innerHeight }
}

/* ---------- 主题、全屏与退出 ---------- */

/** 进入前 <html> 是否已是深色：离开时恢复为它 */
const wasDark = document.documentElement.classList.contains('dark')
/** 本页是否已进入全屏（浏览器拒绝时始终为 false） */
let inFullscreen = false
let leaving = false
/** 本页已卸载：全屏请求在卸载之后才被批准时，要立即退出 */
let unmounted = false

/** 退出全屏（只在确实处于全屏时调用，否则浏览器会拒绝） */
function leaveFullscreen() {
  if (document.fullscreenElement && typeof document.exitFullscreen === 'function') {
    void document.exitFullscreen().catch(() => undefined)
  }
}

/**
 * 请求全屏；拒绝（无用户手势、权限策略）或不支持时只记下没进入，页面照常显示。
 * 请求在离开本页之后才被批准（竞态）时立即退出全屏，不把全屏留给其他页面。
 */
async function enterFullscreen() {
  const el = document.documentElement
  if (typeof el.requestFullscreen !== 'function') return
  try {
    await el.requestFullscreen()
    if (unmounted) {
      leaveFullscreen()
      return
    }
    inFullscreen = document.fullscreenElement !== null
  } catch {
    inFullscreen = false
  }
}

/** 回到查看页，带上时间范围与刷新间隔的 query（不带编辑标记） */
function exit() {
  if (leaving) return
  leaving = true
  const query: Record<string, string> = {}
  for (const k of ['range', 'from', 'to', 'refresh']) {
    const v = route.query[k]
    if (typeof v === 'string') query[k] = v
  }
  void router.push({ name: 'dashboard-view', params: { id: props.id }, query })
}

function onKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape') exit()
}

/** 浏览器退出全屏（全屏中按 Esc 时浏览器先消费按键，只发 fullscreenchange）：视同退出大屏 */
function onFullscreenChange() {
  if (document.fullscreenElement) {
    inFullscreen = true
  } else if (inFullscreen) {
    inFullscreen = false
    exit()
  }
}

onMounted(() => {
  applyTheme(true)
  window.addEventListener('keydown', onKeydown)
  window.addEventListener('resize', onResize)
  document.addEventListener('fullscreenchange', onFullscreenChange)
  clock = setInterval(() => {
    now.value = Date.now()
  }, 1000)
  void enterFullscreen()
  void loadBoard()
})

/** 不论怎样离开（退出、Esc、浏览器后退、其他路由切换）：先摘监听再恢复主题、退出全屏 */
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
  window.removeEventListener('resize', onResize)
  document.removeEventListener('fullscreenchange', onFullscreenChange)
  if (clock) clearInterval(clock)
  unmounted = true
  applyTheme(wasDark)
  leaveFullscreen()
  inFullscreen = false
})
</script>

<template>
  <div class="screen" data-test="screen">
    <div class="stage" :style="stageStyle">
      <header class="screen-head">
        <h1 class="name" data-test="screen-name">{{ board?.name ?? '' }}</h1>
        <span class="clock" data-test="screen-clock">{{ clockText }}</span>
        <span class="refreshed">{{ lastRefreshedAt ? $t('dashboard.updatedAt', { time: formatDateTime(lastRefreshedAt) }) : '' }}</span>
        <el-button data-test="screen-exit" size="large" @click="exit">{{ $t('dashboard.screenExit') }}</el-button>
      </header>
      <main class="screen-body">
        <el-skeleton v-if="state === 'loading'" :rows="8" animated />
        <el-empty v-else-if="state === 'notFound'" :description="$t('dashboard.notFound')" />
        <el-empty v-else-if="state === 'failed'" :description="$t('dashboard.loadFailedRetry')">
          <el-button type="primary" @click="loadBoard">{{ $t('common.retry') }}</el-button>
        </el-empty>
        <el-empty v-else-if="widgets.length === 0" :description="$t('dashboard.emptyBoard')" />
        <DashboardGrid v-else :widgets="widgets">
          <template #default="{ widget: w }">
            <WidgetView :widget="w" :latest="latest" :tables="tables" :round="round" :range="range" :refresh-ms="refreshInterval" @retry="refreshNow" />
          </template>
        </DashboardGrid>
      </main>
    </div>
  </div>
</template>

<style scoped>
.screen {
  position: fixed;
  inset: 0;
  overflow: hidden;
  /* 黑边 */
  background: var(--el-color-black);
}
.stage {
  position: absolute;
  top: 0;
  left: 0;
  display: flex;
  flex-direction: column;
  transform-origin: 0 0;
  box-sizing: border-box;
  padding: 16px 24px 24px;
  background: var(--el-bg-color-page);
  color: var(--el-text-color-primary);
}
.screen-head {
  flex: none;
  display: flex;
  align-items: center;
  gap: 24px;
  height: 56px;
  margin-bottom: 16px;
}
.name {
  flex: 1;
  min-width: 0;
  margin: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 30px;
  font-weight: 600;
}
.clock {
  font-size: 26px;
  font-variant-numeric: tabular-nums;
}
.refreshed {
  font-size: 15px;
  color: var(--cd-text-muted);
}
.screen-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
}
</style>
