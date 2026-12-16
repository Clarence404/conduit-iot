/**
 * 告警的显示文案与纯函数：规则类型、状态筛选、通知状态与事件的中文。界面只用这里的结果。
 * V0.6-B：时间线新事件（指派、取消指派、评论、重新打开）的中文与图标、批量处理结果汇总与跳过原因中文、
 * 恢复原因 MANUAL 的「手工关闭」、按码点计长（与服务端一致）、告警处理错误码的中文提示、用户显示名。
 */
import type { Component } from 'vue'
import { ChatLineSquare, CircleCheck, Lock, RefreshLeft, User, UserFilled, WarningFilled, InfoFilled } from '@element-plus/icons-vue'
import type { AlarmEventView, AlarmNotificationView, AlarmRuleType, AlarmStateFilter, HandleResult, UserRef } from '@/api/alarms'
import { problemCode, problemMessage } from '@/api/errors'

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
  ASSIGNED: '已指派',
  UNASSIGNED: '取消指派',
  COMMENT: '评论',
  REOPENED: '重新打开',
}

/** 时间线事件的图标（评论与处理类事件各自区分） */
export const EVENT_ICONS: Record<AlarmEventView['kind'], Component> = {
  OPENED: WarningFilled,
  RECOVERED: CircleCheck,
  ACKNOWLEDGED: CircleCheck,
  CLOSED: Lock,
  NOTE: InfoFilled,
  ASSIGNED: UserFilled,
  UNASSIGNED: User,
  COMMENT: ChatLineSquare,
  REOPENED: RefreshLeft,
}

/** 时间线事件的颜色类型（el-timeline-item 的 type） */
export const EVENT_TYPES: Record<AlarmEventView['kind'], 'primary' | 'success' | 'warning' | 'danger' | 'info'> = {
  OPENED: 'danger',
  RECOVERED: 'success',
  ACKNOWLEDGED: 'primary',
  CLOSED: 'info',
  NOTE: 'info',
  ASSIGNED: 'primary',
  UNASSIGNED: 'info',
  COMMENT: 'primary',
  REOPENED: 'warning',
}

/** 通知事件类型的中文 */
export const NOTIFY_EVENT_LABELS: Record<AlarmNotificationView['event'], string> = {
  OPENED: '开启通知',
  RECOVERED: '恢复通知',
  DIGEST: '合并通知',
  ASSIGNED: '指派通知',
}

/** 通知状态的中文与标签类型 */
export const NOTIFY_STATUS_META: Record<AlarmNotificationView['status'], { label: string; type: 'success' | 'warning' | 'danger' | 'info' }> = {
  PENDING: { label: '待发送', type: 'warning' },
  SENT: { label: '已发送', type: 'success' },
  FAILED: { label: '发送失败', type: 'danger' },
  MERGED: { label: '已合并', type: 'info' },
}

/**
 * 事件的单行摘要：指派为「指派给 <用户名>」，取消指派为「原指派人 <用户名>」，评论与重新打开没有摘要（返回空串，正文 / 备注另行显示），
 * 其余有说明用说明，否则用值，都没有为「—」。
 */
export function eventText(e: Pick<AlarmEventView, 'message' | 'value'> & { kind?: AlarmEventView['kind'] }): string {
  if (e.kind === 'ASSIGNED') return e.value ? `指派给 ${e.value}` : '—'
  if (e.kind === 'UNASSIGNED') return e.value ? `原指派人 ${e.value}` : '—'
  if (e.kind === 'COMMENT' || e.kind === 'REOPENED') return ''
  return e.message || e.value || '—'
}

/** 批量处理跳过原因的中文（spec 5） */
export const SKIP_REASON_LABELS: Record<string, string> = {
  NOT_FOUND: '不存在或无权',
  CLOSED: '已关闭',
  NOT_CLOSED: '未关闭',
  ASSIGNEE_NO_ACCESS: '被指派人对该设备无权限',
}

/**
 * 批量指派 / 关闭 / 重新打开结果的提示：「成功 N 条[，无变化 U 条]，跳过 M 条[（原因 A x 条、原因 B y 条）]」，
 * 原因按首次出现的顺序分组计数，未知原因原样显示。
 */
export function handleSummary(r: HandleResult): string {
  const parts = [`成功 ${r.changed.length} 条`]
  if (r.unchanged.length) parts.push(`无变化 ${r.unchanged.length} 条`)
  let text = `${parts.join('，')}，跳过 ${r.skipped.length} 条`
  if (r.skipped.length) {
    const counts = new Map<string, number>()
    for (const s of r.skipped) counts.set(s.reason, (counts.get(s.reason) ?? 0) + 1)
    const reasons = [...counts].map(([reason, n]) => `${SKIP_REASON_LABELS[reason] ?? reason} ${n} 条`)
    text += `（${reasons.join('、')}）`
  }
  return text
}

/** 结果是否「全部跳过」：没有改动也没有无需改动的，界面用警告提示 */
export function allSkipped(r: HandleResult): boolean {
  return r.changed.length === 0 && r.unchanged.length === 0 && r.skipped.length > 0
}

/** 恢复原因的显示：MANUAL 为「手工关闭」，空为「—」，其余原样 */
export function recoverReasonText(reason: string | null | undefined): string {
  if (!reason) return '—'
  return reason === 'MANUAL' ? '手工关闭' : reason
}

/** 按 Unicode 码点计长（与服务端评论、备注的长度规则一致；表情等增补字符算 1 个） */
export function codePointLength(text: string): number {
  let n = 0
  for (const _ of text) n++
  return n
}

/** 告警处理错误码的中文提示；其他错误用接口返回的说明 */
const ERROR_MESSAGES: Record<string, string> = {
  ASSIGNEE_NOT_FOUND: '被指派人不存在、已停用或不属于本租户',
  TOO_MANY_COMMENTS: '该告警的评论已达 500 条上限',
  TOO_MANY_IDS: '一次最多处理 100 条告警',
}

/** 把告警处理（指派、关闭、重新打开、评论）的接口错误转为中文提示 */
export function alarmErrorMessage(error: unknown): string {
  const code = problemCode(error)
  return (code && ERROR_MESSAGES[code]) || problemMessage(error)
}

/** 用户的显示：有显示名为「显示名（用户名）」，否则用户名；空为「—」 */
export function userLabel(user: UserRef | null | undefined): string {
  if (!user) return '—'
  return user.displayName ? `${user.displayName}（${user.username}）` : user.username
}
