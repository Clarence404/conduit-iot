/**
 * 告警规则 REST 调用（/api/v1/alarm-rules，V0.5-B spec 3、8）：分页列表、创建、全量修改、启用 / 停用、删除。
 * 读需要 alarm.read，写需要 rule.manage；范围外或无权在 enforce 下返回 404。
 * 常见错误码：400 INVALID_RULE_PARAMS / RULE_PROPERTY_INVALID / INVALID_EMAIL / UNKNOWN_FIELD，409 TOO_MANY_RULES / RULE_VERSION_CONFLICT。
 */
import { http } from './client'
import type { AlarmRuleType, AlarmSeverity } from './alarms'
import type { PageView } from './types'

/** 比较符：大于、大于等于、小于、小于等于、等于、不等于 */
export type Comparator = 'GT' | 'GE' | 'LT' | 'LE' | 'EQ' | 'NE'
/** 按日累计的算法：当天每条上报值求和，或属性本身就是设备当天的累计量 */
export type DailyMethod = 'SUM' | 'DEVICE_TOTAL'
/** 按日累计的比较方向：超过上限、低于下限 */
export type DailyDirection = 'ABOVE' | 'BELOW'

/** 阈值持续参数；value 为 JSON 值：数值属性为数字、BOOL 为布尔、ENUM 为整数 */
export interface ThresholdParams {
  property: string
  op: Comparator
  value: number | boolean
  durationMinutes: number
  recoverMinutes: number
}
/** 离线超时参数（1～1440 分钟） */
export interface OfflineParams {
  offlineMinutes: number
}
/** 按日累计参数 */
export interface DailyParams {
  property: string
  method: DailyMethod
  direction: DailyDirection
  limit: number
}
/** 三种类型参数的并集；具体形状由规则的 type 决定 */
export type RuleParams = ThresholdParams | OfflineParams | DailyParams

/** 规则视图（与服务端 AlarmRuleDtos.RuleView 一致） */
export interface RuleView {
  id: number
  name: string
  type: AlarmRuleType
  severity: AlarmSeverity
  enabled: boolean
  productKey: string
  productName: string | null
  scopeProjectId: number | null
  scopeProjectCode: string | null
  scopeSiteId: number | null
  scopeSiteCode: string | null
  params: RuleParams
  extraEmails: string[]
  description: string | null
  version: number
  /** 规则引用的属性已不在产品物模型中（规则保留但不再触发） */
  propertyMissing: boolean
  /** 当前活跃告警数 */
  activeAlarmCount: number
  createdByName: string | null
  createdAt: string
  updatedAt: string
  /** enforce 授权模式下调用者对该规则范围持有的权限；shadow 模式为 null */
  permissions: string[] | null
}

/** 创建 / 全量修改请求；项目与站点至多填一个（都不填 = 该产品全部设备） */
export interface SaveRuleRequest {
  name: string
  type: AlarmRuleType
  severity: AlarmSeverity
  productKey: string
  projectCode?: string
  siteCode?: string
  params: RuleParams
  extraEmails: string[]
  description: string | null
  enabled?: boolean
}

/** 列表查询条件，均可选 */
export interface RuleQuery {
  productKey?: string
  type?: AlarmRuleType
  page?: number
  size?: number
}

const base = '/api/v1/alarm-rules'

/** 分页列出可见规则（id 倒序）；空条件不传 */
export function listAlarmRules(query: RuleQuery = {}): Promise<PageView<RuleView>> {
  const params = Object.fromEntries(Object.entries(query).filter(([, v]) => v !== undefined && v !== ''))
  return http.get<PageView<RuleView>>(base, { params }).then((r) => r.data)
}

/** 创建规则（201） */
export function createAlarmRule(req: SaveRuleRequest): Promise<RuleView> {
  return http.post<RuleView>(base, req).then((r) => r.data)
}

/** 全量修改规则（类型与产品不可变），版本加一 */
export function updateAlarmRule(id: number, req: SaveRuleRequest): Promise<RuleView> {
  return http.put<RuleView>(`${base}/${id}`, req).then((r) => r.data)
}

/** 启用规则 */
export function enableAlarmRule(id: number): Promise<RuleView> {
  return http.post<RuleView>(`${base}/${id}/enable`).then((r) => r.data)
}

/** 停用规则 */
export function disableAlarmRule(id: number): Promise<RuleView> {
  return http.post<RuleView>(`${base}/${id}/disable`).then((r) => r.data)
}

/** 删除规则（已有告警保留，规则名保留在告警行上） */
export function deleteAlarmRule(id: number): Promise<void> {
  return http.delete(`${base}/${id}`).then(() => undefined)
}
