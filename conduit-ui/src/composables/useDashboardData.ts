/**
 * 仪表盘取数（V0.6-A spec 5.3、5.5）：一轮刷新里先为 DEVICE_TABLE 取设备列表（size = limit），再把 VALUE / GAUGE / BAR / DEVICE_TABLE
 * 的最新值需求合并去重成尽量少的 latest/batch 调用（按 200 项分片）。结果按设备存：查不到的（不存在、其他租户、无权）记 'missing'，
 * 所在分片请求失败的记 'error'（只影响用到这些设备的组件）。
 * 轮询：按看板刷新间隔，只在页面可见（document.visibilityState === 'visible'）时进行；上一轮未完成不发下一轮，手动刷新也并入进行中的那一轮。
 * DEVICE_STATUS、ALARM_LIST、LINE 自己取数：它们监听 round（每轮开始时递增），LINE 再按 max(refresh, 1m) 节流。
 */
import { onScopeDispose, ref, watch, type Ref } from 'vue'
import { telemetryApi } from '@/api/telemetry'
import { deviceApi } from '@/api/devices'
import { problemCode } from '@/api/errors'
import type { DashboardRefresh, DashboardWidget } from '@/api/dashboards'
import type { DeviceView, LatestBatchDevice, LatestBatchItem } from '@/api/types'
import { createVisiblePoller, type VisiblePoller } from './usePolling'
import { scopeParams } from '@/utils/orgScope'
import { refreshMs } from '@/utils/dashboardLayout'

/** 一台设备的最新值 */
export type DeviceLatest = LatestBatchDevice
/** 最新值表中的一项：设备数据、查不到（无权或已删除）、所在请求失败；表中没有该设备 = 尚未取到 */
export type LatestEntry = DeviceLatest | 'missing' | 'error'
/** DEVICE_TABLE 的设备行：ok 为按名称排序的前 limit 台与总数；scopeNotFound 为范围不存在或无权；error 为请求失败 */
export type TableEntry = { status: 'ok'; rows: DeviceView[]; total: number } | { status: 'scopeNotFound' } | { status: 'error' }
/** 兼容 brief 的命名 */
export type TableRows = TableEntry

/** 一轮刷新的标记：n 每轮递增；manual 为手动刷新（LINE 据此跳过节流） */
export interface DashboardRound {
  n: number
  manual: boolean
}

/** 单次批量请求的上限（服务端 1～200 项） */
const MAX_ITEMS = 200
/** 每项属性上限（服务端 1～16 个） */
const MAX_PROPERTIES = 16

/** 把数组切成每片至多 size 个 */
export function chunk<T>(xs: T[], size = MAX_ITEMS): T[][] {
  const out: T[][] = []
  for (let i = 0; i < xs.length; i += size) out.push(xs.slice(i, i + size))
  return out
}

/**
 * 合并各组件的最新值需求：按设备去重、属性去重，保持首次出现的顺序。
 * @param widgets 看板组件
 * @param tableKeys DEVICE_TABLE 组件 id → 本轮取到的设备 Key（没有所选属性的表格不取最新值）
 */
export function collectLatestRequests(widgets: DashboardWidget[], tableKeys: Map<string, string[]>): LatestBatchItem[] {
  const byDevice = new Map<string, string[]>()
  const add = (deviceKey: string, property: string) => {
    const props = byDevice.get(deviceKey)
    if (!props) byDevice.set(deviceKey, [property])
    else if (!props.includes(property)) props.push(property)
  }
  for (const w of widgets) {
    switch (w.type) {
      case 'VALUE':
      case 'GAUGE':
        add(w.config.deviceKey, w.config.property)
        break
      case 'BAR':
        for (const k of w.config.deviceKeys) add(k, w.config.property)
        break
      case 'DEVICE_TABLE':
        for (const k of tableKeys.get(w.id) ?? []) for (const p of w.config.properties) add(k, p)
        break
      default:
        break
    }
  }
  return [...byDevice].map(([deviceKey, properties]) => ({ deviceKey, properties }))
}

/**
 * 把需求拆成请求：每台设备超过 16 个属性时拆成多段，同一段号的项放进同一组请求再按 200 项分片，
 * 保证一次请求里同一设备只出现一次（服务端会合并重复设备的属性，合并后可能超限）。
 */
function planRequests(items: LatestBatchItem[]): LatestBatchItem[][] {
  const parts: LatestBatchItem[][] = []
  for (const item of items) {
    for (let i = 0; i * MAX_PROPERTIES < item.properties.length; i++) {
      ;(parts[i] ??= []).push({ deviceKey: item.deviceKey, properties: item.properties.slice(i * MAX_PROPERTIES, (i + 1) * MAX_PROPERTIES) })
    }
  }
  return parts.flatMap((p) => chunk(p))
}

/** 按名称排序（中文按拼音序） */
function byName(a: DeviceView, b: DeviceView): number {
  return a.name.localeCompare(b.name, 'zh-CN')
}

/**
 * 取一个 DEVICE_TABLE 的设备行：设备列表按范围与产品取前 limit 台（服务端按创建倒序，前端再按名称排序）。
 * 400 ORGANIZATION_NOT_FOUND 为范围不存在或无权。
 */
async function loadTable(w: Extract<DashboardWidget, { type: 'DEVICE_TABLE' }>): Promise<TableEntry> {
  try {
    const page = await deviceApi.list({ productKey: w.config.productKey, ...scopeParams(w.config.scope), page: 1, size: w.config.limit ?? 20 })
    return { status: 'ok', rows: [...page.items].sort(byName), total: page.total }
  } catch (e) {
    return problemCode(e) === 'ORGANIZATION_NOT_FOUND' ? { status: 'scopeNotFound' } : { status: 'error' }
  }
}

/** 页面当前是否可见 */
function visible(): boolean {
  return document.visibilityState === 'visible'
}

/**
 * 仪表盘取数。在组件 setup（或 effectScope）中调用，作用域结束时停止轮询。
 * @param widgets 看板组件（变化时立即重取一轮）
 * @param refresh 刷新间隔（变化时按新间隔重新开始轮询；off 只在初次与手动刷新时取数）
 */
export function useDashboardData(widgets: Readonly<Ref<DashboardWidget[]>>, refresh: Readonly<Ref<DashboardRefresh>>) {
  const latest = ref(new Map<string, LatestEntry>()) as Ref<Map<string, LatestEntry>>
  const tables = ref(new Map<string, TableEntry>()) as Ref<Map<string, TableEntry>>
  const lastRefreshedAt = ref<number | null>(null)
  const round = ref<DashboardRound>({ n: 0, manual: false })

  /** 进行中的一轮；有则手动刷新与轮询都并入它，不重叠 */
  let inflight: Promise<void> | null = null
  let disposed = false

  /** 执行一轮取数 */
  async function load(manual: boolean): Promise<void> {
    round.value = { n: round.value.n + 1, manual }
    const ws = widgets.value

    const tableWidgets = ws.filter((w): w is Extract<DashboardWidget, { type: 'DEVICE_TABLE' }> => w.type === 'DEVICE_TABLE')
    const tableResults = await Promise.all(tableWidgets.map(loadTable))
    if (disposed) return
    const nextTables = new Map<string, TableEntry>()
    const tableKeys = new Map<string, string[]>()
    tableWidgets.forEach((w, i) => {
      const t = tableResults[i]
      nextTables.set(w.id, t)
      if (t.status === 'ok') tableKeys.set(w.id, t.rows.map((d) => d.deviceKey))
    })

    const requests = planRequests(collectLatestRequests(ws, tableKeys))
    const results = await Promise.allSettled(requests.map((items) => telemetryApi.latestBatch(items)))
    if (disposed) return
    const next = new Map<string, LatestEntry>()
    results.forEach((r, i) => {
      if (r.status === 'fulfilled') {
        for (const k of r.value.missing) if (!next.has(k)) next.set(k, 'missing')
        for (const d of r.value.items) {
          const prev = next.get(d.deviceKey)
          if (prev === 'error') continue
          next.set(d.deviceKey, typeof prev === 'object' ? { ...prev, values: [...prev.values, ...d.values] } : d)
        }
      } else {
        // 失败分片里的设备一律记为失败（即使另一段属性已成功，也按失败显示，让用户重试）
        for (const item of requests[i]) next.set(item.deviceKey, 'error')
      }
    })
    tables.value = nextTables
    latest.value = next
    lastRefreshedAt.value = Date.now()
  }

  /** 发起一轮；已有进行中的一轮时返回它，不重叠 */
  function start(manual: boolean): Promise<void> {
    if (!inflight) {
      inflight = load(manual).finally(() => {
        inflight = null
      })
    }
    return inflight
  }

  /** 立即刷新一轮（手动刷新、组件重试） */
  function refreshNow(): Promise<void> {
    return start(true)
  }

  let poller: VisiblePoller | null = null
  /** off 且挂载时页面隐藏：等页面第一次可见时取一次 */
  let pendingOnce: (() => void) | null = null

  function clearPendingOnce() {
    if (pendingOnce) document.removeEventListener('visibilitychange', pendingOnce)
    pendingOnce = null
  }

  /** 按当前间隔重建轮询：可见时立即取一轮再按间隔轮询；off 时只取一次（隐藏则等到可见），之后只靠手动刷新 */
  function restart() {
    poller?.dispose()
    poller = null
    clearPendingOnce()
    const ms = refreshMs(refresh.value)
    if (ms !== null) {
      poller = createVisiblePoller(() => (visible() ? start(false) : undefined), ms)
      poller.start()
    } else if (visible()) {
      void start(false)
    } else {
      pendingOnce = () => {
        if (!visible()) return
        clearPendingOnce()
        void start(false)
      }
      document.addEventListener('visibilitychange', pendingOnce)
    }
  }

  watch(refresh, restart)
  // 组件变化（看板加载完成、编辑）时重取：进行中的一轮读的是旧组件，等它结束后再取一轮
  watch(
    widgets,
    () => {
      if (!inflight) {
        void start(false)
        return
      }
      void inflight.then(() => {
        if (!disposed) void start(false)
      })
    },
    { deep: true },
  )
  restart()

  onScopeDispose(() => {
    disposed = true
    poller?.dispose()
    clearPendingOnce()
  })

  return { latest, tables, lastRefreshedAt, round, refreshNow }
}
