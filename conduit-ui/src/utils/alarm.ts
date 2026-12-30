/**
 * 告警的显示文案与纯函数：规则类型、状态筛选、通知状态与事件的文字（词条 alarm.*，读取时按当前语言取）。界面只用这里的结果。
 * V0.6-B：时间线新事件（指派、取消指派、评论、重新打开）的文字与图标、批量处理结果汇总与跳过原因、
 * 恢复原因 MANUAL 的「手工关闭」、按码点计长（与服务端一致）、告警处理错误一律显示后端 detail、用户显示名。
 */
import type { Component } from 'vue'
import { ChatLineSquare, CircleCheck, Lock, RefreshLeft, User, UserFilled, WarningFilled, InfoFilled } from '@element-plus/icons-vue'
import type { AlarmEventView, AlarmNotificationView, AlarmRuleType, AlarmStateFilter, AlarmView, HandleResult, UserRef } from '@/api/alarms'
import { problemMessage } from '@/api/errors'
import { t } from '@/i18n'
import { lazyLabels } from '@/i18n/lazyLabels'

/** 规则类型的文字（按当前语言） */
export const RULE_TYPE_LABELS: Record<AlarmRuleType, string> = lazyLabels(['THRESHOLD', 'OFFLINE', 'DAILY'], 'alarm.ruleType')

/** 状态筛选项（缺省「活跃与待确认」）；label 读取时按当前语言取文字 */
export const STATE_FILTER_OPTIONS: { value: AlarmStateFilter; readonly label: string }[] = (
  ['OPEN_OR_UNACKED', 'ACTIVE', 'UNACKED', 'CLOSED', 'ALL'] as AlarmStateFilter[]
).map((value) => ({
  value,
  get label() {
    return t(`alarm.stateFilter.${value}`)
  },
}))

/** 时间线事件类型的文字（按当前语言） */
export const EVENT_LABELS: Record<AlarmEventView['kind'], string> = lazyLabels(
  ['OPENED', 'RECOVERED', 'ACKNOWLEDGED', 'CLOSED', 'NOTE', 'ASSIGNED', 'UNASSIGNED', 'COMMENT', 'REOPENED'],
  'alarm.event',
)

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

/** 通知事件类型的文字（按当前语言） */
export const NOTIFY_EVENT_LABELS: Record<AlarmNotificationView['event'], string> = lazyLabels(
  ['OPENED', 'RECOVERED', 'DIGEST', 'ASSIGNED'],
  'alarm.notifyEvent',
)

/** 通知状态的标签类型与文字 */
function notifyStatus(status: AlarmNotificationView['status'], type: 'success' | 'warning' | 'danger' | 'info') {
  return {
    type,
    get label() {
      return t(`alarm.notifyStatus.${status}`)
    },
  }
}

export const NOTIFY_STATUS_META: Record<AlarmNotificationView['status'], { readonly label: string; type: 'success' | 'warning' | 'danger' | 'info' }> = {
  PENDING: notifyStatus('PENDING', 'warning'),
  SENT: notifyStatus('SENT', 'success'),
  FAILED: notifyStatus('FAILED', 'danger'),
  MERGED: notifyStatus('MERGED', 'info'),
}

/**
 * 事件的单行摘要：指派为「指派给 <用户名>」，取消指派为「原指派人 <用户名>」，评论与重新打开没有摘要（返回空串，正文 / 备注另行显示），
 * 其余有说明用说明，否则用值，都没有为「—」。
 */
export function eventText(e: Pick<AlarmEventView, 'message' | 'value'> & { kind?: AlarmEventView['kind'] }): string {
  if (e.kind === 'ASSIGNED') return e.value ? t('alarm.assignedTo', { value: e.value }) : '—'
  if (e.kind === 'UNASSIGNED') return e.value ? t('alarm.previousAssignee', { value: e.value }) : '—'
  if (e.kind === 'COMMENT' || e.kind === 'REOPENED') return ''
  return e.message || e.value || '—'
}

/** 批量处理跳过原因的文字（spec 5，按当前语言） */
export const SKIP_REASON_LABELS: Record<string, string> = lazyLabels(
  ['NOT_FOUND', 'CLOSED', 'NOT_CLOSED', 'ASSIGNEE_NO_ACCESS'],
  'alarm.skipReason',
)

/**
 * 批量指派 / 关闭 / 重新打开结果的提示：「成功 N 条[，无变化 U 条]，跳过 M 条[（原因 A x 条、原因 B y 条）]」，
 * 原因按首次出现的顺序分组计数，未知原因原样显示。
 */
export function handleSummary(r: HandleResult): string {
  const parts = [t('alarm.summary.changed', { n: r.changed.length })]
  if (r.unchanged.length) parts.push(t('alarm.summary.unchanged', { n: r.unchanged.length }))
  parts.push(t('alarm.summary.skipped', { n: r.skipped.length }))
  const text = parts.join(t('alarm.summary.separator'))
  if (!r.skipped.length) return text
  const counts = new Map<string, number>()
  for (const s of r.skipped) counts.set(s.reason, (counts.get(s.reason) ?? 0) + 1)
  const reasons = [...counts].map(([reason, n]) => t('alarm.summary.reason', { reason: SKIP_REASON_LABELS[reason] ?? reason, n }))
  return t('alarm.summary.withReasons', { text, reasons: reasons.join(t('common.listSeparator')) })
}

/** 结果是否「全部跳过」：没有改动也没有无需改动的，界面用警告提示 */
export function allSkipped(r: HandleResult): boolean {
  return r.changed.length === 0 && r.unchanged.length === 0 && r.skipped.length > 0
}

/** 恢复原因的显示：MANUAL 为「手工关闭」，空为「—」，其余原样 */
export function recoverReasonText(reason: string | null | undefined): string {
  if (!reason) return '—'
  return reason === 'MANUAL' ? t('alarm.manualClose') : reason
}

/** 按 Unicode 码点计长（与服务端评论、备注的长度规则一致；表情等增补字符算 1 个） */
export function codePointLength(text: string): number {
  let n = 0
  for (const _ of text) n++
  return n
}

/**
 * 把告警处理（指派、关闭、重新打开、评论）的接口错误转为提示：一律显示后端 detail（已按 Accept-Language 本地化，含上限等动态数字），
 * 界面不再按码另给文字（国际化 A 裁定：前端文字只用于后端 detail 不含的上下文补充，告警处理没有这类补充）。
 */
export function alarmErrorMessage(error: unknown): string {
  return problemMessage(error)
}

/** 用户的显示：有显示名为「显示名（用户名）」，否则用户名；空为「—」 */
export function userLabel(user: UserRef | null | undefined): string {
  if (!user) return '—'
  return user.displayName ? t('common.named', { name: user.displayName, identifier: user.username }) : user.username
}

/**
 * 是不是手工关闭的：已关闭且有关闭人。不看 recoverReason：从待确认手工关闭的告警恢复原因不是 MANUAL；
 * 重新打开会清空 closedByName 而 recoverReason 仍为 MANUAL。
 */
export function manuallyClosed(alarm: Pick<AlarmView, 'state' | 'closedByName'>): boolean {
  return alarm.state === 'CLOSED' && alarm.closedByName != null
}
