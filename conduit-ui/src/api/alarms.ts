/**
 * 告警 REST 调用（/api/v1/alarms，V0.5-B spec 4、7）：分页列表、详情（含时间线与通知记录）、批量确认。
 * 读需要 alarm.read，确认需要 alarm.ack；范围外的详情 404，批量确认中范围外的列入 skipped。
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
  /** 调用者能否确认该告警（行级权限） */
  canAck: boolean
}

/** 时间线的一行；系统事件 actorName 为空 */
export interface AlarmEventView {
  kind: 'OPENED' | 'RECOVERED' | 'ACKNOWLEDGED' | 'CLOSED' | 'NOTE'
  at: string
  value: string | null
  message: string | null
  actorName: string | null
  note: string | null
}

/** 通知记录的一行（来自发件箱） */
export interface AlarmNotificationView {
  event: 'OPENED' | 'RECOVERED' | 'DIGEST'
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
