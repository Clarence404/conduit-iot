/** 告警的显示文案与纯函数：规则类型、状态筛选、通知状态与事件的中文。界面只用这里的结果。 */
import type { AlarmEventView, AlarmNotificationView, AlarmRuleType, AlarmStateFilter } from '@/api/alarms'

/** 规则类型的中文 */
export const RULE_TYPE_LABELS: Record<AlarmRuleType, string> = {
  THRESHOLD: '阈值持续',
  OFFLINE: '离线超时',
  DAILY: '按日累计',
}

/** 状态筛选项（缺省「活跃与待确认」） */
export const STATE_FILTER_OPTIONS: { value: AlarmStateFilter; label: string }[] = [
  { value: 'OPEN_OR_UNACKED', label: '活跃与待确认' },
  { value: 'ACTIVE', label: '仅活跃' },
  { value: 'UNACKED', label: '仅待确认' },
  { value: 'CLOSED', label: '已关闭' },
  { value: 'ALL', label: '全部' },
]

/** 时间线事件类型的中文 */
export const EVENT_LABELS: Record<AlarmEventView['kind'], string> = {
  OPENED: '告警开启',
  RECOVERED: '已恢复',
  ACKNOWLEDGED: '已确认',
  CLOSED: '已关闭',
  NOTE: '系统备注',
}

/** 通知事件类型的中文 */
export const NOTIFY_EVENT_LABELS: Record<AlarmNotificationView['event'], string> = {
  OPENED: '开启通知',
  RECOVERED: '恢复通知',
  DIGEST: '合并通知',
}

/** 通知状态的中文与标签类型 */
export const NOTIFY_STATUS_META: Record<AlarmNotificationView['status'], { label: string; type: 'success' | 'warning' | 'danger' | 'info' }> = {
  PENDING: { label: '待发送', type: 'warning' },
  SENT: { label: '已发送', type: 'success' },
  FAILED: { label: '发送失败', type: 'danger' },
  MERGED: { label: '已合并', type: 'info' },
}

/** 恢复原因 / 事件值的单行摘要：有说明用说明，否则用值，都没有为「—」 */
export function eventText(e: Pick<AlarmEventView, 'message' | 'value'>): string {
  return e.message || e.value || '—'
}
