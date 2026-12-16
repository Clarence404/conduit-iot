/**
 * 仪表盘布局工具（V0.6-A spec 5.2、5.3、5.6）：
 * - 布局类型别名（与服务端 schema 1 一致，定义在 api/dashboards）；
 * - validateLayout：与服务端 LayoutValidator 同一套规则的前端校验，返回首个错误的中文说明（服务端为准）。
 *   可选字段显式给 null 与不给相同；unit 空串视为未给；severities 空数组视为全部级别；
 * - overlaps / compact：组件重叠判断（边相接不算）与向上压紧（编辑器「整理」）；
 * - snap / moveWidget / resizeWidget / placeAtBottom / nextWidgetId：编辑器的吸附、移动、缩放（越界或重叠返回 null，调用方退回原位并提示）、
 *   新组件的位置与 id；
 * - effectiveTimeRange / resolveRange：查看页的时间范围，query（?range= 或 ?from=&to=）覆盖看板设置，无效的 query 回退到看板设置。
 */
import type { LocationQuery } from 'vue-router'
import type { DashboardLayout, DashboardRangePreset, DashboardRefresh, DashboardTimeRange, DashboardWidget, WidgetType } from '@/api/dashboards'
import { MAX_SPAN_MS, MIN_SPAN_MS, quickRange } from './historyRange'

export type { WidgetType }
/** 布局（schema 1） */
export type Layout = DashboardLayout
/** 一个组件 */
export type Widget = DashboardWidget
/** 刷新间隔 */
export type RefreshInterval = DashboardRefresh

/** 网格列数 */
export const GRID_COLUMNS = 24
/** 网格行高（px） */
export const ROW_HEIGHT = 32
/** 每个仪表盘最多组件数 */
export const MAX_WIDGETS = 30
/** 布局上限（字节，按 PostgreSQL jsonb 文本口径） */
export const MAX_LAYOUT_BYTES = 262144

/** 时间范围预设，顺序即下拉顺序 */
export const RANGE_PRESETS: readonly DashboardRangePreset[] = ['1h', '6h', '24h', '7d', '30d']
/** 刷新间隔可选值 */
export const REFRESH_OPTIONS: readonly DashboardRefresh[] = ['off', '10s', '30s', '1m', '5m']
/** 缺省时间范围与刷新间隔（同服务端补齐的缺省值） */
export const DEFAULT_RANGE: DashboardTimeRange = { preset: '24h' }
export const DEFAULT_REFRESH: DashboardRefresh = '30s'

/** 刷新间隔的毫秒数；off 为 null */
export function refreshMs(r: DashboardRefresh): number | null {
  switch (r) {
    case 'off':
      return null
    case '10s':
      return 10_000
    case '30s':
      return 30_000
    case '1m':
      return 60_000
    case '5m':
      return 300_000
  }
}

/* ---------- 校验（与服务端 LayoutValidator 同口径） ---------- */

const WIDGET_ID = /^[A-Za-z0-9_-]{1,32}$/
const IDENTIFIER = /^[A-Za-z][A-Za-z0-9_]{0,63}$/
const PRODUCT_KEY = /^[A-Za-z0-9_.-]{1,32}$/
const ORG_CODE = /^[a-z][a-z0-9-]{1,31}$/
/** 空白（含 Unicode 空格分隔符）与控制字符 */
const BAD_KEY_CHAR = /[\s\p{Zs}\p{Cc}]/u

const TOP_FIELDS = ['schema', 'settings', 'widgets']
const SETTINGS_FIELDS = ['timeRange', 'refresh']
const WIDGET_FIELDS = ['id', 'type', 'title', 'x', 'y', 'w', 'h', 'config']
const THRESHOLD_FIELDS = ['warning', 'critical', 'direction']
const SERIES_FIELDS = ['deviceKey', 'property', 'label']
const SCOPE_FIELDS = ['type', 'code']
const SCOPE_TYPES = ['TENANT', 'PROJECT', 'SITE', 'ASSET']
const SEVERITIES = ['CRITICAL', 'MAJOR', 'MINOR']
const CONFIG_FIELDS: Record<WidgetType, string[]> = {
  VALUE: ['deviceKey', 'property', 'unit', 'decimals', 'thresholds'],
  GAUGE: ['deviceKey', 'property', 'min', 'max', 'unit', 'decimals', 'thresholds'],
  LINE: ['series'],
  BAR: ['property', 'deviceKeys', 'unit', 'decimals', 'sort'],
  DEVICE_STATUS: ['scope'],
  DEVICE_TABLE: ['scope', 'productKey', 'properties', 'limit'],
  ALARM_LIST: ['scope', 'severities', 'limit'],
  TEXT: ['text'],
}

type Obj = Record<string, unknown>

/** 校验失败：带 JSON 路径的中文说明 */
class LayoutError extends Error {}

function fail(path: string, reason: string): never {
  throw new LayoutError(`${path} ${reason}`)
}

function isObj(v: unknown): v is Obj {
  return typeof v === 'object' && v !== null && !Array.isArray(v)
}

/** 按字符（码点）计长度，与服务端「字」的口径一致 */
function len(s: string): number {
  return [...s].length
}

/** 字段值：显式 null 的可选字段按未给处理（返回 undefined） */
function opt(o: Obj, field: string): unknown {
  return o[field] === null ? undefined : o[field]
}

function rejectUnknown(o: Obj, allowed: string[], prefix: string) {
  for (const k of Object.keys(o)) if (!allowed.includes(k)) fail(prefix + k, '未知字段')
}

function requireText(o: Obj, field: string, path: string): string {
  const v = o[field]
  if (typeof v !== 'string' || v === '') fail(path, '必须是非空文本')
  return v
}

function requireEnum(o: Obj, field: string, path: string, values: string[]): string {
  const v = o[field]
  if (typeof v !== 'string' || !values.includes(v)) fail(path, `取值只能是 ${[...values].sort().join('、')}`)
  return v
}

function requireInt(o: Obj, field: string, path: string, min: number, max: number): number {
  const v = o[field]
  if (typeof v !== 'number' || !Number.isInteger(v) || v < min || v > max) fail(path, `须为 ${min}～${max} 的整数`)
  return v
}

function requireNumber(o: Obj, field: string, path: string): number {
  const v = o[field]
  if (typeof v !== 'number' || !Number.isFinite(v)) fail(path, '须为数字')
  return v
}

function requireArray(o: Obj, field: string, path: string, min: number, max: number): unknown[] {
  const v = o[field]
  if (!Array.isArray(v) || v.length < min || v.length > max) fail(path, `须为 ${min}～${max} 项的数组`)
  return v
}

function keyValue(v: unknown, path: string): string {
  if (typeof v !== 'string') fail(path, '设备 Key 必须是文本')
  if (v === '' || len(v) > 32 || BAD_KEY_CHAR.test(v)) fail(path, '设备 Key 须为 1～32 个字符，不含空白与控制字符')
  return v
}

function requireIdentifier(o: Obj, field: string, path: string) {
  const v = o[field]
  if (typeof v !== 'string' || !IDENTIFIER.test(v)) fail(path, '属性标识须以字母开头，只含字母、数字和下划线，最长 64 位')
}

function validateTimeRange(tr: unknown) {
  const path = 'settings.timeRange'
  if (!isObj(tr)) fail(path, 'timeRange 必须是 JSON 对象')
  if ('preset' in tr) {
    rejectUnknown(tr, ['preset'], `${path}.`)
    requireEnum(tr, 'preset', `${path}.preset`, [...RANGE_PRESETS])
    return
  }
  rejectUnknown(tr, ['from', 'to'], `${path}.`)
  const from = tr.from
  const to = tr.to
  if (typeof from !== 'number' || !Number.isInteger(from)) fail(`${path}.from`, '须为毫秒时间戳（整数）')
  if (typeof to !== 'number' || !Number.isInteger(to)) fail(`${path}.to`, '须为毫秒时间戳（整数）')
  const span = to - from
  if (from < 0 || span < MIN_SPAN_MS || span > MAX_SPAN_MS) fail(path, '自定义时间范围的跨度须在 1 分钟～30 天之间')
}

function validateSettings(root: Obj) {
  const s = opt(root, 'settings')
  if (s === undefined) return
  if (!isObj(s)) fail('settings', 'settings 必须是 JSON 对象')
  rejectUnknown(s, SETTINGS_FIELDS, 'settings.')
  const tr = opt(s, 'timeRange')
  if (tr !== undefined) validateTimeRange(tr)
  const r = opt(s, 'refresh')
  if (r !== undefined && (typeof r !== 'string' || !(REFRESH_OPTIONS as readonly string[]).includes(r))) {
    fail('settings.refresh', 'refresh 只能是 off、10s、30s、1m、5m')
  }
}

function optionalDisplay(c: Obj, cp: string) {
  const unit = opt(c, 'unit')
  if (unit !== undefined && unit !== '' && (typeof unit !== 'string' || len(unit) > 16)) fail(`${cp}.unit`, '单位须为不超过 16 字的文本')
  if (opt(c, 'decimals') !== undefined) requireInt(c, 'decimals', `${cp}.decimals`, 0, 6)
}

function optionalThresholds(c: Obj, cp: string) {
  const t = opt(c, 'thresholds')
  if (t === undefined) return
  const tp = `${cp}.thresholds`
  if (!isObj(t)) fail(tp, 'thresholds 必须是 JSON 对象')
  rejectUnknown(t, THRESHOLD_FIELDS, `${tp}.`)
  const warning = opt(t, 'warning')
  const critical = opt(t, 'critical')
  if (warning === undefined && critical === undefined) fail(tp, '阈值须至少给出 warning 或 critical 之一')
  if (warning !== undefined) requireNumber(t, 'warning', `${tp}.warning`)
  if (critical !== undefined) requireNumber(t, 'critical', `${tp}.critical`)
  requireEnum(t, 'direction', `${tp}.direction`, ['ABOVE', 'BELOW'])
}

function validateScope(c: Obj, cp: string) {
  const sp = `${cp}.scope`
  const scope = c.scope
  if (!isObj(scope)) fail(sp, 'scope 必须是 JSON 对象')
  rejectUnknown(scope, SCOPE_FIELDS, `${sp}.`)
  const type = requireEnum(scope, 'type', `${sp}.type`, SCOPE_TYPES)
  const code = opt(scope, 'code')
  if (type === 'TENANT') {
    if (code !== undefined) fail(`${sp}.code`, '全租户范围不带 code')
    return
  }
  if (typeof code !== 'string' || !ORG_CODE.test(code)) fail(`${sp}.code`, '范围编码须为 2～32 位小写字母、数字或连字符，以字母开头')
}

function limit(c: Obj, cp: string, max: number) {
  if (opt(c, 'limit') !== undefined) requireInt(c, 'limit', `${cp}.limit`, 1, max)
}

/** 一个组件的公共字段与 config；返回网格位置 */
function validateWidget(w: unknown, path: string, ids: Set<string>): [number, number, number, number] {
  if (!isObj(w)) fail(path, '组件必须是 JSON 对象')
  rejectUnknown(w, WIDGET_FIELDS, `${path}.`)
  const id = requireText(w, 'id', `${path}.id`)
  if (!WIDGET_ID.test(id)) fail(`${path}.id`, '组件 id 须为 1～32 位字母、数字、下划线或连字符')
  if (ids.has(id)) fail(`${path}.id`, `组件 id 重复：${id}`)
  ids.add(id)
  const type = requireText(w, 'type', `${path}.type`)
  // 只认自有键：constructor / toString 等原型上的名字也是未知类型（否则取到函数后抛异常）
  if (!Object.hasOwn(CONFIG_FIELDS, type)) fail(`${path}.type`, '未知的组件类型')
  const allowed = CONFIG_FIELDS[type as WidgetType]
  const title = opt(w, 'title')
  if (title !== undefined && (typeof title !== 'string' || len(title) > 64)) fail(`${path}.title`, '标题须为不超过 64 字的文本')
  const x = requireInt(w, 'x', `${path}.x`, 0, GRID_COLUMNS - 1)
  const y = requireInt(w, 'y', `${path}.y`, 0, 199)
  const width = requireInt(w, 'w', `${path}.w`, 2, GRID_COLUMNS)
  const height = requireInt(w, 'h', `${path}.h`, 2, 24)

  const cp = `${path}.config`
  const c = w.config
  if (!isObj(c)) fail(cp, 'config 必须是 JSON 对象')
  rejectUnknown(c, allowed, `${cp}.`)
  switch (type as WidgetType) {
    case 'VALUE':
      keyValue(c.deviceKey, `${cp}.deviceKey`)
      requireIdentifier(c, 'property', `${cp}.property`)
      optionalDisplay(c, cp)
      optionalThresholds(c, cp)
      break
    case 'GAUGE': {
      keyValue(c.deviceKey, `${cp}.deviceKey`)
      requireIdentifier(c, 'property', `${cp}.property`)
      const min = requireNumber(c, 'min', `${cp}.min`)
      const max = requireNumber(c, 'max', `${cp}.max`)
      if (!(min < max)) fail(`${cp}.max`, '量程上限须大于下限')
      optionalDisplay(c, cp)
      optionalThresholds(c, cp)
      break
    }
    case 'LINE': {
      const series = requireArray(c, 'series', `${cp}.series`, 1, 8)
      series.forEach((s, i) => {
        const sp = `${cp}.series[${i}]`
        if (!isObj(s)) fail(sp, '序列必须是 JSON 对象')
        rejectUnknown(s, SERIES_FIELDS, `${sp}.`)
        keyValue(s.deviceKey, `${sp}.deviceKey`)
        requireIdentifier(s, 'property', `${sp}.property`)
        const label = opt(s, 'label')
        if (label !== undefined && (typeof label !== 'string' || len(label) > 64)) fail(`${sp}.label`, '序列名称须为不超过 64 字的文本')
      })
      break
    }
    case 'BAR': {
      requireIdentifier(c, 'property', `${cp}.property`)
      const keys = requireArray(c, 'deviceKeys', `${cp}.deviceKeys`, 1, 20)
      const seen = new Set<string>()
      keys.forEach((k, i) => {
        const key = keyValue(k, `${cp}.deviceKeys[${i}]`)
        if (seen.has(key)) fail(`${cp}.deviceKeys[${i}]`, `设备重复：${key}`)
        seen.add(key)
      })
      requireEnum(c, 'sort', `${cp}.sort`, ['NONE', 'DESC', 'ASC'])
      optionalDisplay(c, cp)
      break
    }
    case 'DEVICE_STATUS':
      validateScope(c, cp)
      break
    case 'DEVICE_TABLE': {
      validateScope(c, cp)
      const pk = c.productKey
      if (typeof pk !== 'string' || !PRODUCT_KEY.test(pk)) fail(`${cp}.productKey`, '须为 1～32 位字母、数字、下划线、点或连字符')
      const props = requireArray(c, 'properties', `${cp}.properties`, 0, 6)
      const seen = new Set<string>()
      props.forEach((p, i) => {
        if (typeof p !== 'string' || !IDENTIFIER.test(p)) fail(`${cp}.properties[${i}]`, '属性标识须以字母开头，只含字母、数字和下划线，最长 64 位')
        if (seen.has(p)) fail(`${cp}.properties[${i}]`, `属性重复：${p}`)
        seen.add(p)
      })
      limit(c, cp, 50)
      break
    }
    case 'ALARM_LIST': {
      validateScope(c, cp)
      const sev = opt(c, 'severities')
      if (sev !== undefined && !(Array.isArray(sev) && sev.length === 0)) {
        const list = requireArray(c, 'severities', `${cp}.severities`, 0, SEVERITIES.length)
        const seen = new Set<string>()
        list.forEach((s, i) => {
          if (typeof s !== 'string' || !SEVERITIES.includes(s) || seen.has(s)) fail(`${cp}.severities[${i}]`, '告警级别只能是 CRITICAL、MAJOR、MINOR，且不能重复')
          seen.add(s)
        })
      }
      limit(c, cp, 20)
      break
    }
    case 'TEXT': {
      const text = requireText(c, 'text', `${cp}.text`)
      if (len(text) > 2000) fail(`${cp}.text`, '文本不能超过 2000 字')
      break
    }
  }
  return [x, y, width, height]
}

/** 布局按 jsonb 文本口径的字节数：紧凑 JSON 的 UTF-8 字节数 + 每个冒号与逗号后的一个空格（同服务端） */
function jsonbTextBytes(v: unknown): number {
  const compact = new TextEncoder().encode(JSON.stringify(v)).length
  const spaces = (n: unknown): number => {
    if (Array.isArray(n)) return (n.length > 0 ? n.length - 1 : 0) + n.reduce((s: number, c) => s + spaces(c), 0)
    if (isObj(n)) {
      const vals = Object.values(n)
      return vals.length > 0 ? 2 * vals.length - 1 + vals.reduce((s: number, c) => s + spaces(c), 0) : 0
    }
    return 0
  }
  return compact + spaces(v)
}

/**
 * 按服务端规则校验布局（结构与格式，不查设备、属性与组织对象是否存在）。
 * 判断顺序同服务端：大小 → 顶层结构 → 组件数 → 逐个组件 → 越界与重叠。
 * @returns 首个错误的中文说明（含 JSON 路径，如「widgets[2].w 须为 2～24 的整数」）；合法时为 null
 */
export function validateLayout(l: Layout): string | null {
  try {
    const root: unknown = l
    if (root === null || root === undefined) fail('$', '布局不能为空')
    if (jsonbTextBytes(root) > MAX_LAYOUT_BYTES) fail('$', '布局超过 256 KiB')
    if (!isObj(root)) fail('$', '布局必须是 JSON 对象')
    rejectUnknown(root, TOP_FIELDS, '')
    const schema = opt(root, 'schema')
    if (schema !== undefined && schema !== 1) fail('schema', 'schema 只能是 1')
    validateSettings(root)
    const widgets = root.widgets
    if (!Array.isArray(widgets)) fail('widgets', 'widgets 必须是数组')
    if (widgets.length > MAX_WIDGETS) fail('widgets', `组件不能超过 ${MAX_WIDGETS} 个`)
    const ids = new Set<string>()
    const boxes = widgets.map((w, i) => validateWidget(w, `widgets[${i}]`, ids))
    boxes.forEach((a, i) => {
      if (a[0] + a[2] > GRID_COLUMNS) fail(`widgets[${i}]`, `组件超出网格右边界（x + w 不能大于 ${GRID_COLUMNS}）`)
      for (let j = 0; j < i; j++) {
        const b = boxes[j]
        const disjoint = a[0] + a[2] <= b[0] || b[0] + b[2] <= a[0] || a[1] + a[3] <= b[1] || b[1] + b[3] <= a[1]
        if (!disjoint) fail(`widgets[${i}]`, `组件与 widgets[${j}] 重叠`)
      }
    })
    return null
  } catch (e) {
    if (e instanceof LayoutError) return e.message
    throw e
  }
}

/* ---------- 网格 ---------- */

/** 两个组件是否重叠；边相接不算 */
export function overlaps(a: Pick<Widget, 'x' | 'y' | 'w' | 'h'>, b: Pick<Widget, 'x' | 'y' | 'w' | 'h'>): boolean {
  return a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h
}

/**
 * 向上压紧：按 (y, x) 顺序把每个组件放到不与已放组件重叠的最小 y（列不变），返回新数组（不修改输入）。
 * 输入本身不重叠时结果也不重叠，且相对上下次序不变。
 */
export function compact(ws: Widget[]): Widget[] {
  const sorted = [...ws].sort((a, b) => a.y - b.y || a.x - b.x)
  const placed: Widget[] = []
  for (const w of sorted) {
    let y = 0
    let moved: Widget = { ...w, y }
    while (placed.some((p) => overlaps(p, moved))) {
      y += 1
      moved = { ...w, y }
    }
    placed.push(moved)
  }
  const byId = new Map(placed.map((w) => [w.id, w]))
  return ws.map((w) => byId.get(w.id)!)
}

/** y 的上限（含）：y 0～199 */
export const MAX_Y = 199
/** 组件宽高的范围：w 2～24、h 2～24 */
export const MIN_SIZE = 2
export const MAX_H = 24

/** 像素位移按单元格吸附：四舍五入到整格（可为负） */
export function snap(px: number, cell: number): number {
  if (!(cell > 0)) return 0
  const n = Math.round(px / cell)
  return n === 0 ? 0 : n
}

/** 位置与尺寸是否在网格内：x 0～23、x + w ≤ 24、y 0～199、w 2～24、h 2～24 */
function inBounds(b: Pick<Widget, 'x' | 'y' | 'w' | 'h'>): boolean {
  return (
    Number.isInteger(b.x) && Number.isInteger(b.y) && Number.isInteger(b.w) && Number.isInteger(b.h) &&
    b.x >= 0 && b.y >= 0 && b.y <= MAX_Y &&
    b.w >= MIN_SIZE && b.w <= GRID_COLUMNS && b.x + b.w <= GRID_COLUMNS &&
    b.h >= MIN_SIZE && b.h <= MAX_H
  )
}

/** 把 id 组件改成 patch 后的位置 / 尺寸；不存在、越界或与其他组件重叠时为 null。返回新数组，不修改输入 */
function place(ws: Widget[], id: string, patch: Partial<Pick<Widget, 'x' | 'y' | 'w' | 'h'>>): Widget[] | null {
  const target = ws.find((w) => w.id === id)
  if (!target) return null
  const next = { ...target, ...patch } as Widget
  if (!inBounds(next)) return null
  if (ws.some((w) => w.id !== id && overlaps(w, next))) return null
  return ws.map((w) => (w.id === id ? next : w))
}

/**
 * 移动组件到 (x, y)。
 * @returns 新数组；组件不存在、越界或与其他组件重叠时为 null（调用方退回原位并提示）
 */
export function moveWidget(ws: Widget[], id: string, x: number, y: number): Widget[] | null {
  return place(ws, id, { x, y })
}

/**
 * 把组件缩放为 w × h（左上角不动）。
 * @returns 新数组；组件不存在、尺寸不在 2～24、超出右边界或与其他组件重叠时为 null
 */
export function resizeWidget(ws: Widget[], id: string, w: number, h: number): Widget[] | null {
  return place(ws, id, { w, h })
}

/**
 * 新组件的位置：放在全部组件的下方、靠左（x = 0），不挤动已有组件。
 * @returns 位置；下方已没有空间（y 超过 199）时为 null
 */
export function placeAtBottom(ws: Widget[], w: number, h: number): { x: number; y: number } | null {
  const y = ws.reduce((m, c) => Math.max(m, c.y + c.h), 0)
  return inBounds({ x: 0, y, w, h }) ? { x: 0, y } : null
}

/** 新组件 id：w-<n>，n 取现有 w-<数字> 的最大值 + 1，保证板内不重复 */
export function nextWidgetId(ws: Widget[]): string {
  let max = 0
  for (const w of ws) {
    const m = /^w-(\d+)$/.exec(w.id)
    if (m) max = Math.max(max, Number(m[1]))
  }
  let n = max + 1
  while (ws.some((w) => w.id === `w-${n}`)) n++
  return `w-${n}`
}

/* ---------- 时间范围 ---------- */

/** query 单值：数组取第一个，非字符串为 null */
function queryValue(q: LocationQuery, key: string): string | null {
  const v = q[key]
  const s = Array.isArray(v) ? v[0] : v
  return typeof s === 'string' ? s : null
}

/** 严格的非负整数毫秒（拒绝小数、科学计数与空串） */
function parseMs(s: string | null): number | null {
  if (s === null || !/^\d{1,15}$/.test(s)) return null
  return Number(s)
}

/** 自定义区间是否合法：起点早于终点、跨度 1 分钟～30 天 */
function validSpan(from: number, to: number): boolean {
  const span = to - from
  return from >= 0 && span >= MIN_SPAN_MS && span <= MAX_SPAN_MS
}

/** query 中的时间范围覆盖：?range=<预设> 或 ?from=&to=（毫秒）；无效或没有时为 null */
export function queryTimeRange(query: LocationQuery): DashboardTimeRange | null {
  const range = queryValue(query, 'range')
  if (range !== null) {
    return (RANGE_PRESETS as readonly string[]).includes(range) ? { preset: range as DashboardRangePreset } : null
  }
  const from = parseMs(queryValue(query, 'from'))
  const to = parseMs(queryValue(query, 'to'))
  return from !== null && to !== null && validSpan(from, to) ? { from, to } : null
}

/** 看板设置的时间范围；缺省或（异常数据）不合法时为 24h */
function boardTimeRange(settings: Layout['settings']): DashboardTimeRange {
  const tr = settings?.timeRange
  if (tr && 'preset' in tr && (RANGE_PRESETS as readonly string[]).includes(tr.preset)) return tr
  if (tr && 'from' in tr && Number.isInteger(tr.from) && Number.isInteger(tr.to) && validSpan(tr.from, tr.to)) return tr
  return DEFAULT_RANGE
}

/** 查看页生效的时间范围（未解析为毫秒）与来源：query 有效时用 query，否则用看板设置 */
export function effectiveTimeRange(settings: Layout['settings'], query: LocationQuery): { range: DashboardTimeRange; source: 'query' | 'board' } {
  const q = queryTimeRange(query)
  return q ? { range: q, source: 'query' } : { range: boardTimeRange(settings), source: 'board' }
}

/** 时间范围解析为毫秒区间：预设以 now 为终点 */
export function rangeToMs(range: DashboardTimeRange, now: number): { from: number; to: number } {
  return 'preset' in range ? quickRange(range.preset, now) : { from: range.from, to: range.to }
}

/**
 * 查看页的时间范围（毫秒）：query 覆盖看板设置；无效的 query（未知预设、from ≥ to、跨度不足 1 分钟或超过 30 天、非整数）回退到看板设置。
 * @param settings 看板设置
 * @param query 路由 query
 * @param now 当前毫秒（预设的终点）
 */
export function resolveRange(
  settings: Layout['settings'],
  query: LocationQuery,
  now: number,
): { from: number; to: number; source: 'query' | 'board' } {
  const { range, source } = effectiveTimeRange(settings, query)
  return { ...rangeToMs(range, now), source }
}

/** 查看页生效的刷新间隔：query 的 ?refresh= 有效时覆盖看板设置，否则用看板设置（缺省 30s） */
export function effectiveRefresh(settings: Layout['settings'], query: LocationQuery): DashboardRefresh {
  const q = queryValue(query, 'refresh')
  if (q !== null && (REFRESH_OPTIONS as readonly string[]).includes(q)) return q as DashboardRefresh
  const s = settings?.refresh
  return s && (REFRESH_OPTIONS as readonly string[]).includes(s) ? s : DEFAULT_REFRESH
}

/** 时间范围的中文文案 */
export const RANGE_LABELS: Record<DashboardRangePreset, string> = {
  '1h': '最近 1 小时',
  '6h': '最近 6 小时',
  '24h': '最近 24 小时',
  '7d': '最近 7 天',
  '30d': '最近 30 天',
}

/** 刷新间隔的中文文案 */
export const REFRESH_LABELS: Record<DashboardRefresh, string> = {
  off: '不自动刷新',
  '10s': '每 10 秒',
  '30s': '每 30 秒',
  '1m': '每 1 分钟',
  '5m': '每 5 分钟',
}

/** 组件类型的中文名，顺序即编辑器「添加组件」的顺序 */
export const WIDGET_TYPE_LABELS: Record<WidgetType, string> = {
  VALUE: '数值',
  GAUGE: '仪表',
  LINE: '折线',
  BAR: '柱状图',
  DEVICE_STATUS: '设备状态',
  DEVICE_TABLE: '设备表',
  ALARM_LIST: '告警列表',
  TEXT: '文本',
}
