/** 首页 REST 调用（只读，按当前租户与可见范围统计）：总览、当前状态、趋势。没有权限或读不到的部分为 null，不用 0 代替。 */
import { http } from './client'
import type { AlarmView } from './alarms'
import type { OverviewView } from './types'

/** 需要关注的原因：离线、从未上报、今天告警频繁 */
export type AttentionReason = 'OFFLINE' | 'NEVER_REPORTED' | 'FREQUENT_ALARMS'

export interface AttentionDevice {
  deviceKey: string
  name: string
  productName: string | null
  reason: AttentionReason
  /** 离线开始的时刻（毫秒），其他原因为 null */
  since: number | null
  /** 今天新增的告警数，其他原因为 null */
  count: number | null
}

export interface SiteStatus {
  siteCode: string
  name: string
  deviceCount: number
  onlineCount: number | null
  activeAlarms: number | null
}

export interface HomeStatus {
  alarms: { critical: number; major: number; minor: number; mine: number; top: AlarmView[] } | null
  attention: AttentionDevice[] | null
  sites: SiteStatus[] | null
}

/** 一个时间点（开始时刻，毫秒）的数量；null 表示没有统计 */
export interface TrendPoint {
  at: number
  count: number | null
}

/** 上报条数；todayDone 与 yesterdaySameTime 只算已经过完的小时，数据不全时都为 null */
export interface Uplink {
  hours: TrendPoint[]
  today: number | null
  todayDone: number | null
  yesterdaySameTime: number | null
}

export interface HomeActivity {
  uplink: Uplink | null
  alarms: TrendPoint[] | null
}

export const overviewApi = {
  get: () => http.get<OverviewView>('/api/v1/overview').then((r) => r.data),
  status: () => http.get<HomeStatus>('/api/v1/overview/status').then((r) => r.data),
  activity: () => http.get<HomeActivity>('/api/v1/overview/activity').then((r) => r.data),
}
