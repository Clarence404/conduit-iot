/**
 * 仪表盘 REST 调用与类型（V0.6-A spec 5.2～5.4，与服务端 DashboardDtos、LayoutValidator 一致）：
 * 分页列表（不含 layout，带 widgetCount）、详情、创建、整体修改、删除、复制。读需要 dashboard.read，其余需要 dashboard.manage。
 * 错误码：400 INVALID_LAYOUT（带 path）/ LAYOUT_TOO_LARGE / TOO_MANY_WIDGETS / LAYOUT_OVERLAP / INVALID_REQUEST / UNKNOWN_FIELD，
 * 404 SCOPE_NOT_FOUND，409 DASHBOARD_VERSION_CONFLICT（带 version、updatedByName，见 errors.versionConflict）/
 * DASHBOARD_NAME_EXISTS / TOO_MANY_DASHBOARDS。
 */
import { http } from './client'
import type { AlarmSeverity } from './alarms'
import type { OrgRef, PageView } from './types'

/* ---------- 布局 JSON（schema 1） ---------- */

/** 刷新间隔，缺省 30s */
export type DashboardRefresh = 'off' | '10s' | '30s' | '1m' | '5m'
/** 时间范围预设，缺省 24h */
export type DashboardRangePreset = '1h' | '6h' | '24h' | '7d' | '30d'
/** 时间范围：预设，或自定义毫秒区间（跨度 1 分钟～30 天） */
export type DashboardTimeRange = { preset: DashboardRangePreset } | { from: number; to: number }

/** 看板设置；服务端返回的规范化布局总是补齐两项 */
export interface DashboardSettings {
  timeRange: DashboardTimeRange
  refresh: DashboardRefresh
}

/** 组件类型 */
export type WidgetType = 'VALUE' | 'GAUGE' | 'LINE' | 'BAR' | 'DEVICE_STATUS' | 'DEVICE_TABLE' | 'ALARM_LIST' | 'TEXT'

/** 阈值：方向必填，warning / critical 至少一个；越过时分别用警告色 / 危险色 */
export interface WidgetThresholds {
  warning?: number
  critical?: number
  direction: 'ABOVE' | 'BELOW'
}

/** 单值显示的可选项：unit / decimals 缺省取物模型 */
interface DisplayOptions {
  unit?: string
  decimals?: number
}

export interface ValueConfig extends DisplayOptions {
  deviceKey: string
  property: string
  thresholds?: WidgetThresholds
}

export interface GaugeConfig extends DisplayOptions {
  deviceKey: string
  property: string
  min: number
  max: number
  thresholds?: WidgetThresholds
}

/** 折线的一条序列 */
export interface LineSeries {
  deviceKey: string
  property: string
  label?: string
}

export interface LineConfig {
  /** 1～8 条，最多两种单位 */
  series: LineSeries[]
}

export interface BarConfig extends DisplayOptions {
  property: string
  /** 1～20 台 */
  deviceKeys: string[]
  sort: 'NONE' | 'DESC' | 'ASC'
}

/** 组件范围按编码引用组织对象（可到资产）；TENANT 无 code */
export type WidgetScope = OrgRef

export interface DeviceStatusConfig {
  scope: WidgetScope
}

export interface DeviceTableConfig {
  scope: WidgetScope
  productKey: string
  /** 0～6 个属性标识 */
  properties: string[]
  /** 1～50，缺省 20 */
  limit?: number
}

export interface AlarmListConfig {
  scope: WidgetScope
  /** 不重复；缺省或空 = 全部级别 */
  severities?: AlarmSeverity[]
  /** 1～20，缺省 10 */
  limit?: number
}

export interface TextConfig {
  /** ≤ 2000 字，纯文本显示，不渲染 HTML */
  text: string
}

/** 组件的公共字段：网格 24 列，x 0～23、w 2～24、x + w ≤ 24，y 0～199、h 2～24，互不重叠 */
interface WidgetBase {
  /** ^[A-Za-z0-9_-]{1,32}$，板内唯一 */
  id: string
  /** ≤ 64，可空 */
  title?: string
  x: number
  y: number
  w: number
  h: number
}

/** 一个组件：按 type 区分 config */
export type DashboardWidget = WidgetBase &
  (
    | { type: 'VALUE'; config: ValueConfig }
    | { type: 'GAUGE'; config: GaugeConfig }
    | { type: 'LINE'; config: LineConfig }
    | { type: 'BAR'; config: BarConfig }
    | { type: 'DEVICE_STATUS'; config: DeviceStatusConfig }
    | { type: 'DEVICE_TABLE'; config: DeviceTableConfig }
    | { type: 'ALARM_LIST'; config: AlarmListConfig }
    | { type: 'TEXT'; config: TextConfig }
  )

/** 布局：服务端返回的规范化布局 schema 恒为 1、settings 已补齐；提交时两者可省略 */
export interface DashboardLayout {
  schema?: 1
  settings?: Partial<DashboardSettings>
  widgets: DashboardWidget[]
}

/* ---------- 范围与视图 ---------- */

/**
 * 请求中的仪表盘范围：全租户须显式写 {type:'TENANT'}；项目 / 站点按编码（type 可省略，给了须一致）。资产不能作为仪表盘范围。
 * 由 OrgRef 转换见 utils/orgScope.dashboardScopeInput。
 */
export type DashboardScopeInput =
  | { type: 'TENANT' }
  | { type?: 'PROJECT'; projectCode: string }
  | { type?: 'SITE'; siteCode: string }

/** 仪表盘范围视图；TENANT 的 code、name 为 null */
export interface DashboardScopeView {
  type: 'TENANT' | 'PROJECT' | 'SITE'
  code: string | null
  name: string | null
}

/**
 * 仪表盘视图。permissions 为调用者在范围上持有的 dashboard.* 权限（enforce），shadow 模式为 null；
 * layout 在列表中为 null。
 */
export interface DashboardView {
  id: number
  name: string
  description: string | null
  scope: DashboardScopeView
  widgetCount: number
  version: number
  createdByName: string
  updatedByName: string
  createdAt: string
  updatedAt: string
  permissions: string[] | null
  layout: DashboardLayout | null
}

/** 列表查询：keyword 按名称模糊匹配（%、_、\ 按字面）；page 从 1 开始 */
export interface DashboardQuery {
  keyword?: string
  page?: number
  size?: number
}

/** 创建：scope 缺省为全租户，layout 缺省为空板 */
export interface CreateDashboardRequest {
  name: string
  description?: string | null
  scope?: DashboardScopeInput
  layout?: DashboardLayout
}

/**
 * 修改（整体替换）：scope 必填（全租户写 {type:'TENANT'}，漏传 400，不会静默改成全租户）；
 * description 省略即清除说明；expectedVersion 为进入编辑时的版本，不符 409 DASHBOARD_VERSION_CONFLICT。
 */
export interface UpdateDashboardRequest {
  name: string
  description?: string | null
  scope: DashboardScopeInput
  layout: DashboardLayout
  expectedVersion: number
}

const base = '/api/v1/dashboards'

export const dashboardApi = {
  /** 分页列表（更新时间倒序），不含 layout；空关键字不传 */
  list: (q: DashboardQuery = {}) =>
    http
      .get<PageView<DashboardView>>(base, { params: { ...q, keyword: q.keyword || undefined } })
      .then((r) => r.data),
  /** 详情（含 layout 与 version）；不存在或不可见 404 */
  get: (id: number) => http.get<DashboardView>(`${base}/${id}`).then((r) => r.data),
  create: (req: CreateDashboardRequest) => http.post<DashboardView>(base, req).then((r) => r.data),
  /** 整体修改；成功 version + 1 */
  update: (id: number, req: UpdateDashboardRequest) => http.put<DashboardView>(`${base}/${id}`, req).then((r) => r.data),
  remove: (id: number) => http.delete(`${base}/${id}`).then(() => undefined),
  /** 复制：name 缺省「原名 副本」（重名追加序号）；范围与布局照抄 */
  copy: (id: number, name?: string) =>
    http.post<DashboardView>(`${base}/${id}/copy`, name ? { name } : {}).then((r) => r.data),
}
