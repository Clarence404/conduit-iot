/**
 * 设备列表筛选条件与路由 query 的互相转换（纯函数）：解析（非法值忽略）、序列化、接口参数、
 * 日期范围与毫秒时间戳互转、「更多筛选」中生效条件计数。
 * query 键：productKey、keyword、online、status、reported、access（V0.4-D）、protocol（V1.1-D）、siteCode / assetCode（V0.6-A，至多一个）、createdFrom、createdTo。另提供设备状态的名称（按当前语言）与标签样式（含 V0.4-B 已退役）。
 */
import type { AccessProtocol, DeviceStatus } from '@/api/types'
import { COLLECTED_PROTOCOLS, DIRECT_PROTOCOLS } from './protocol'
import type { TagType } from './commandStatus'
import { t } from '@/i18n'

/** 设备状态标签：名称、颜色与样式；已退役为灰色描边标签，与「禁用」区分 */
export interface DeviceStatusMeta {
  label: string
  tagType: TagType
  effect: 'light' | 'plain'
}

const DEVICE_STATUS: Record<DeviceStatus, Omit<DeviceStatusMeta, 'label'>> = {
  ENABLED: { tagType: 'success', effect: 'light' },
  DISABLED: { tagType: 'info', effect: 'light' },
  RETIRED: { tagType: 'info', effect: 'plain' },
}

/** 设备状态的名称（调用时按当前语言取） */
function statusLabel(status: DeviceStatus): string {
  return t(`device.status.${status}`)
}

/** 设备状态的标签；未知状态原样显示 */
export function deviceStatusMeta(status: string): DeviceStatusMeta {
  const meta = DEVICE_STATUS[status as DeviceStatus]
  return meta ? { label: statusLabel(status as DeviceStatus), ...meta } : { label: status, tagType: 'info', effect: 'light' }
}

/** 状态筛选下拉的选项（不含「全部」）；label 是 getter，读取时才按当前语言取文字 */
export const DEVICE_STATUS_OPTIONS: { value: DeviceStatus; readonly label: string }[] = (['ENABLED', 'DISABLED', 'RETIRED'] as DeviceStatus[]).map(
  (value) => ({
    value,
    get label() {
      return statusLabel(value)
    },
  }),
)

export type OnlineFilter = '' | 'true' | 'false'
export type StatusFilter = '' | DeviceStatus
/** 最后上报：RECENT 1 小时内有上报；STALE 有上报但超过 1 小时；NEVER 从未上报 */
export type ReportedFilter = '' | 'RECENT' | 'STALE' | 'NEVER'
/** 接入方式（V0.4-D）：DIRECT 没有网关（直连，含网关设备自身）；GATEWAY 经网关接入（已绑定网关） */
export type AccessFilter = '' | 'DIRECT' | 'GATEWAY'

/** 设备列表的全部筛选条件；空串/null 表示不筛选。创建时间为 [createdFrom, createdTo) 毫秒区间，两者同时有或同时无。 */
export interface DeviceFilters {
  productKey: string
  keyword: string
  online: OnlineFilter
  status: StatusFilter
  reported: ReportedFilter
  access: AccessFilter
  /** 接入协议（V1.1-D）；与 access 在同一个下拉里选，只会有一个 */
  protocol: AccessProtocol | ''
  /** 站点 / 资产范围（V0.6-A）：两者至多一个非空；资产含后代资产的设备（服务端缺省 includeDescendants=true） */
  siteCode: string
  assetCode: string
  createdFrom: number | null
  createdTo: number | null
}

/** GET /api/v1/devices 的筛选类参数（不含分页）；未设置的条件缺省 */
export interface DeviceFilterParams {
  productKey?: string
  keyword?: string
  online?: boolean
  status?: DeviceStatus
  reported?: Exclude<ReportedFilter, ''>
  access?: Exclude<AccessFilter, ''>
  protocol?: AccessProtocol
  siteCode?: string
  assetCode?: string
  createdFrom?: number
  createdTo?: number
}

/** 没有任何筛选的初始值 */
export function emptyDeviceFilters(): DeviceFilters {
  return { productKey: '', keyword: '', online: '', status: '', reported: '', access: '', protocol: '', siteCode: '', assetCode: '', createdFrom: null, createdTo: null }
}

/** 取 query 值：数组取第一项，非字符串忽略 */
function first(v: unknown): string {
  const x = Array.isArray(v) ? v[0] : v
  return typeof x === 'string' ? x : ''
}

/** 只接受整数毫秒（纯数字字符串），否则 null */
function parseMillis(v: string): number | null {
  return /^\d{1,15}$/.test(v) ? Number(v) : null
}

/**
 * 从路由 query 解析筛选条件。枚举值不合法则忽略该项；创建时间必须两端都是合法整数且 from < to，否则两端一起忽略；
 * siteCode 与 assetCode 同时出现时两者都忽略（服务端对多个范围参数返回 400 INVALID_FILTER）。
 */
export function parseDeviceQuery(query: Record<string, unknown>): DeviceFilters {
  const f = emptyDeviceFilters()
  f.productKey = first(query.productKey)
  f.keyword = first(query.keyword).trim()
  const online = first(query.online)
  if (online === 'true' || online === 'false') f.online = online
  const status = first(query.status)
  if (status === 'ENABLED' || status === 'DISABLED' || status === 'RETIRED') f.status = status
  const reported = first(query.reported)
  if (reported === 'RECENT' || reported === 'STALE' || reported === 'NEVER') f.reported = reported
  const access = first(query.access)
  if (access === 'DIRECT' || access === 'GATEWAY') f.access = access
  const protocol = first(query.protocol) as AccessProtocol
  if (!f.access && [...DIRECT_PROTOCOLS, ...COLLECTED_PROTOCOLS].includes(protocol)) f.protocol = protocol
  const siteCode = first(query.siteCode)
  const assetCode = first(query.assetCode)
  if (!(siteCode && assetCode)) {
    f.siteCode = siteCode
    f.assetCode = assetCode
  }
  const from = parseMillis(first(query.createdFrom))
  const to = parseMillis(first(query.createdTo))
  if (from !== null && to !== null && from < to) {
    f.createdFrom = from
    f.createdTo = to
  }
  return f
}

/** 序列化为路由 query：只包含有值的条件 */
export function toDeviceQuery(f: DeviceFilters): Record<string, string> {
  const q: Record<string, string> = {}
  if (f.productKey) q.productKey = f.productKey
  if (f.keyword) q.keyword = f.keyword
  if (f.online) q.online = f.online
  if (f.status) q.status = f.status
  if (f.reported) q.reported = f.reported
  if (f.access) q.access = f.access
  if (f.protocol) q.protocol = f.protocol
  if (f.siteCode) q.siteCode = f.siteCode
  if (f.assetCode) q.assetCode = f.assetCode
  if (f.createdFrom !== null && f.createdTo !== null) {
    q.createdFrom = String(f.createdFrom)
    q.createdTo = String(f.createdTo)
  }
  return q
}

/** 转为接口参数：online 变布尔，空条件省略 */
export function toDeviceParams(f: DeviceFilters): DeviceFilterParams {
  const p: DeviceFilterParams = {}
  if (f.productKey) p.productKey = f.productKey
  if (f.keyword) p.keyword = f.keyword
  if (f.online) p.online = f.online === 'true'
  if (f.status) p.status = f.status
  if (f.reported) p.reported = f.reported
  if (f.access) p.access = f.access
  if (f.protocol) p.protocol = f.protocol
  if (f.siteCode) p.siteCode = f.siteCode
  if (f.assetCode) p.assetCode = f.assetCode
  if (f.createdFrom !== null && f.createdTo !== null) {
    p.createdFrom = f.createdFrom
    p.createdTo = f.createdTo
  }
  return p
}

/** 日期选择器的起止日期 → [起始日本地 0 点, 结束日次日本地 0 点) 毫秒区间（用日历运算，夏令时日也正确） */
export function dayRangeToMillis(start: Date, end: Date): { from: number; to: number } {
  return {
    from: new Date(start.getFullYear(), start.getMonth(), start.getDate()).getTime(),
    to: new Date(end.getFullYear(), end.getMonth(), end.getDate() + 1).getTime(),
  }
}

/** 毫秒区间 → 日期选择器的 [起始日, 结束日]（结束日是 to 前 1 毫秒所在的那一天） */
export function millisToDayRange(from: number, to: number): [Date, Date] {
  const s = new Date(from)
  const e = new Date(to - 1)
  return [new Date(s.getFullYear(), s.getMonth(), s.getDate()), new Date(e.getFullYear(), e.getMonth(), e.getDate())]
}

/** 「更多筛选」里生效的条件个数：最后上报、创建时间 */
export function hiddenFilterCount(f: DeviceFilters): number {
  return (f.reported ? 1 : 0) + (f.createdFrom !== null && f.createdTo !== null ? 1 : 0)
}

/** 是否有任何筛选生效（用于区分「没有设备」与「没有符合条件的设备」） */
export function hasAnyFilter(f: DeviceFilters): boolean {
  return Boolean(f.productKey || f.keyword || f.online || f.status || f.access || f.protocol || f.siteCode || f.assetCode) || hiddenFilterCount(f) > 0
}

/** 两组筛选条件是否完全相同（按序列化结果比较） */
export function sameDeviceFilters(a: DeviceFilters, b: DeviceFilters): boolean {
  return JSON.stringify(toDeviceQuery(a)) === JSON.stringify(toDeviceQuery(b))
}

/**
 * 路由 query 是否已是规范形式（等于其解析结果再序列化）：含非法值、重复键、无关键或多余空值时为 false，
 * 页面据此用 router.replace 把 URL 改写成规范形式。
 */
export function isCanonicalQuery(query: Record<string, unknown>): boolean {
  const canonical = toDeviceQuery(parseDeviceQuery(query))
  const keys = Object.keys(query)
  return keys.length === Object.keys(canonical).length && keys.every((k) => query[k] === canonical[k])
}
