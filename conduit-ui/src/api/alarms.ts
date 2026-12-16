/**
 * 告警 REST 调用（/api/v1/alarms，V0.5-B spec 4、7）：分页列表、详情（含时间线与通知记录）、批量确认。
 * 读需要 alarm.read，确认需要 alarm.ack；范围外的详情 404，批量确认中范围外的列入 skipped。
 * V0.6-B（spec 3）：指派、手工关闭、重新打开、评论（均要求 alarm.ack）、单条告警候选人（alarm.ack）、
 * 租户级候选人与「我的待处理」计数（alarm.read），列表增加 assignee 筛选。
 */
import { http } from './client'
import type { PageView } from './types'
import type { ScopeParams } from '@/utils/orgScope'

/** 告警级别：紧急 / 重要 / 次要 */
export type AlarmSeverity = 'CRITICAL' | 'MAJOR' | 'MINOR'
/** 规则类型：阈值持续 / 离线超时 / 按日累计 */
export type AlarmRuleType = 'THRESHOLD' | 'OFFLINE' | 'DAILY'
/** 告警状态：活跃、已恢复待确认、已关闭（已恢复且已确认） */
export type AlarmState = 'ACTIVE' | 'UNACKED' | 'CLOSED'
/** 列表状态筛选：缺省 OPEN_OR_UNACKED（活跃与待确认） */
export type AlarmStateFilter = 'OPEN_OR_UNACKED' | AlarmState | 'ALL'

/** 用户引用（指派人、候选人）：displayName 可为空，界面回退到用户名 */
export interface UserRef {
  username: string
  displayName: string | null
}

/** 告警行视图（与服务端 AlarmDtos.AlarmView 一致）；ruleId 为 null 表示规则已删除 */
export interface AlarmView {
  id: number
  ruleId: number | null
  ruleName: string
  ruleType: AlarmRuleType
  severity: AlarmSeverity
  productKey: string
  productName: string | null
  deviceKey: string
  deviceName: string | null
  siteName: string | null
  state: AlarmState
  status: 'ACTIVE' | 'RECOVERED'
  openedAt: string
  openValue: string | null
  openMessage: string | null
  recoveredAt: string | null
  recoverValue: string | null
  recoverReason: string | null
  ackedAt: string | null
  ackedByName: string | null
  ackNote: string | null
  closedAt: string | null
  /** 调用者能否确认该告警（行级权限）；V0.6-B 起同时表示能否指派、关闭、重新打开与评论 */
  canAck: boolean
  /** 指派人（V0.6-B），未指派为 null；旧数据可能没有该字段 */
  assignee?: UserRef | null
  /** 最近一次指派的时刻 */
  assignedAt?: string | null
  /** 手工关闭的操作人；自动关闭与未关闭为 null */
  closedByName?: string | null
}

/** 时间线的一行；系统事件 actorName 为空 */
export interface AlarmEventView {
  kind: 'OPENED' | 'RECOVERED' | 'ACKNOWLEDGED' | 'CLOSED' | 'NOTE' | 'ASSIGNED' | 'UNASSIGNED' | 'COMMENT' | 'REOPENED'
  at: string
  value: string | null
  message: string | null
  actorName: string | null
  note: string | null
}

/** 通知记录的一行（来自发件箱） */
export interface AlarmNotificationView {
  event: 'OPENED' | 'RECOVERED' | 'DIGEST' | 'ASSIGNED'
  status: 'PENDING' | 'SENT' | 'FAILED' | 'MERGED'
  createdAt: string
  sentAt: string | null
  attempts: number
  lastError: string | null
}

/** 告警详情；channelConfigured 为 false 时邮件通道未配置，通知照写但不发送 */
export interface AlarmDetail {
  alarm: AlarmView
  events: AlarmEventView[]
  notifications: AlarmNotificationView[]
  channelConfigured: boolean
}

/** 批量确认结果：新确认、此前已确认、不存在或无权（不区分）的告警 id */
export interface AckResult {
  acked: number[]
  alreadyAcked: number[]
  skipped: number[]
}

/** 批量处理跳过的一条：reason 为 NOT_FOUND / CLOSED / NOT_CLOSED / ASSIGNEE_NO_ACCESS（未知值原样显示） */
export interface HandleSkipped {
  id: number
  reason: string
}

/** 批量指派 / 关闭 / 重新打开的结果：改动、无需改动（只有指派会有）、跳过及原因 */
export interface HandleResult {
  changed: number[]
  unchanged: number[]
  skipped: HandleSkipped[]
}

/**
 * 列表查询条件，均可选；from / to 为开启时刻毫秒（左闭右开）。
 * 范围参数（V0.6-A spec 4.3）按告警设备的当前归属过滤，语义同设备列表。
 */
export interface AlarmQuery extends ScopeParams {
  state?: AlarmStateFilter
  severity?: AlarmSeverity
  type?: AlarmRuleType
  productKey?: string
  deviceKey?: string
  from?: number
  to?: number
  /** 指派筛选：me / none / 用户名 */
  assignee?: string
  page?: number
  size?: number
}

const base = '/api/v1/alarms'

/** 分页列出可见告警（开启时刻倒序）；空条件不传 */
export function listAlarms(query: AlarmQuery = {}): Promise<PageView<AlarmView>> {
  const params = Object.fromEntries(Object.entries(query).filter(([, v]) => v !== undefined && v !== ''))
  return http.get<PageView<AlarmView>>(base, { params }).then((r) => r.data)
}

/** 告警详情；范围外 404 */
export function getAlarm(id: number): Promise<AlarmDetail> {
  return http.get<AlarmDetail>(`${base}/${id}`).then((r) => r.data)
}

/** 批量确认（1～100 条，备注 ≤ 256 字符） */
export function ackAlarms(ids: number[], note: string): Promise<AckResult> {
  return http.post<AckResult>(`${base}/ack`, { ids, note }).then((r) => r.data)
}

/** 批量指派（1～100 条）；assignee 为 null 即取消指派。备注可选（≤ 256 码点），未传或去首尾空白后为空时请求体不带 note 字段 */
export function assignAlarms(ids: number[], assignee: string | null, note?: string): Promise<HandleResult> {
  const body: { ids: number[]; assignee: string | null; note?: string } = { ids, assignee }
  const trimmed = note?.trim()
  if (trimmed) body.note = trimmed
  return http.post<HandleResult>(`${base}/assign`, body).then((r) => r.data)
}

/** 批量手工关闭（1～100 条，备注必填）；不发通知 */
export function closeAlarms(ids: number[], note: string): Promise<HandleResult> {
  return http.post<HandleResult>(`${base}/close`, { ids, note }).then((r) => r.data)
}

/** 批量重新打开已关闭的告警（1～100 条，备注必填）；回到待确认，指派保留 */
export function reopenAlarms(ids: number[], note: string): Promise<HandleResult> {
  return http.post<HandleResult>(`${base}/reopen`, { ids, note }).then((r) => r.data)
}

/** 评论（1～1000 码点）；返回新写入的时间线事件。已达 500 条 409 TOO_MANY_COMMENTS */
export function commentAlarm(id: number, text: string): Promise<AlarmEventView> {
  return http.post<AlarmEventView>(`${base}/${id}/comments`, { text }).then((r) => r.data)
}

/** 单条告警的候选被指派人（对该设备有 alarm.read 的本租户启用用户，最多 50 个）；范围外 404 */
export function alarmCandidates(id: number, keyword?: string): Promise<UserRef[]> {
  const params = keyword ? { keyword } : {}
  return http.get<UserRef[]>(`${base}/${id}/assignees`, { params }).then((r) => r.data)
}

/** 租户级候选人（「指派给」筛选与批量指派）：只列与调用者共享 alarm.read 位置的用户，最多 50 个 */
export function tenantAlarmAssignees(keyword?: string): Promise<UserRef[]> {
  const params = keyword ? { keyword } : {}
  return http.get<UserRef[]>(`${base}/assignees`, { params }).then((r) => r.data)
}

/** 我的待处理：指派给我且未关闭的告警数（与列表 assignee=me 同一查询） */
export function myAlarmCount(): Promise<number> {
  return http.get<{ count: number }>(`${base}/mine/count`).then((r) => r.data.count)
}
