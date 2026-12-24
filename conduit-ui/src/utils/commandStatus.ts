/**
 * 设备指令的显示文案：状态标签与颜色（spec 7.2，文字经词条 command.* 在调用时取得）、轮询用的终态判断、回执 / 参数 / 耗时 / 操作人的紧凑文本。
 * 状态含义见 spec 5.3：TIMED_OUT 是「结果未知」而不是失败，之后的证据仍可能把它改写为成功或失败。
 */
import type { CommandStatus, CommandView } from '@/api/types'
import { t } from '@/i18n'

/** el-tag 的颜色类型 */
export type TagType = 'success' | 'danger' | 'warning' | 'info' | 'primary'

/** 状态的显示：标签（按当前语言）与 el-tag 颜色 */
export interface StatusMeta {
  label: string
  tagType: TagType
}

const STATUS_TAGS: Record<CommandStatus, TagType> = {
  PENDING: 'primary',
  SENT: 'primary',
  SUCCEEDED: 'success',
  FAILED: 'danger',
  TIMED_OUT: 'warning',
  NOT_SENT: 'info',
}

/** 全部指令状态，顺序即筛选下拉的顺序 */
export const COMMAND_STATUSES = Object.keys(STATUS_TAGS) as CommandStatus[]

const REASONS = ['NO_SUBSCRIBER', 'EXPIRED_BEFORE_SEND', 'NO_DISPATCH_REPORT', 'TAKEOVER_UNKNOWN']

/** 原因代码的文字；未知代码原样返回 */
export function reasonText(reason: string): string {
  return REASONS.includes(reason) ? t(`command.reason.${reason}`) : reason
}

/**
 * 状态的标签与颜色：NOT_SENT 带上原因（「未下发：设备未订阅指令」）；未知状态原样显示为灰色。
 * @param failureReason NOT_SENT / TIMED_OUT 的原因，可空
 */
export function statusMeta(status: CommandStatus, failureReason: string | null): StatusMeta {
  const tagType = STATUS_TAGS[status]
  if (!tagType) {
    return { label: status, tagType: 'info' }
  }
  const label = t(`command.status.${status}`)
  if (status === 'NOT_SENT' && failureReason) {
    return { label: t('command.statusWithReason', { status: label, reason: reasonText(failureReason) }), tagType }
  }
  return { label, tagType }
}

/**
 * 轮询意义上的终态：SUCCEEDED / FAILED / NOT_SENT / TIMED_OUT。
 * TIMED_OUT 之后仍可能被迟到的证据改写，但界面不再自动轮询，由用户手动刷新列表。
 */
export function isTerminal(status: CommandStatus): boolean {
  return status !== 'PENDING' && status !== 'SENT'
}

/** 对象的 JSON 单行文本；null、undefined 与空对象显示「—」 */
export function jsonText(value: unknown): string {
  if (value === null || value === undefined) {
    return '—'
  }
  if (typeof value === 'object' && !Array.isArray(value) && Object.keys(value as object).length === 0) {
    return '—'
  }
  return JSON.stringify(value)
}

/**
 * 回执列的文本：code -1 显示「设备判定已过期，未执行」；其他回执为「code N · message · data」；
 * 尚无回执时，TIMED_OUT 显示原因，其余为「—」；回执晚于超时或未发送判定时附「超时后回执」。
 */
export function replyText(c: CommandView): string {
  const parts: string[] = []
  if (c.replyCode === -1) {
    parts.push(t('command.deviceExpired'))
  } else if (c.replyCode !== null && c.replyCode !== undefined) {
    parts.push(t('command.code', { code: c.replyCode }))
    if (c.replyMessage) parts.push(c.replyMessage)
    const data = jsonText(c.replyData)
    if (data !== '—') parts.push(data)
  } else if (c.status === 'TIMED_OUT' && c.failureReason) {
    parts.push(reasonText(c.failureReason))
  }
  if (c.lateReply && c.replyCode !== null && c.replyCode !== undefined) {
    parts.push(t('command.lateReply'))
  }
  return parts.length ? parts.join(' · ') : '—'
}

/** 从创建到结束的耗时：不足 1 秒显示毫秒，否则显示一位小数的秒；未结束为「—」 */
export function durationText(c: CommandView): string {
  if (!c.finishedAt) {
    return '—'
  }
  const ms = new Date(c.finishedAt).getTime() - new Date(c.createdAt).getTime()
  if (!Number.isFinite(ms) || ms < 0) {
    return '—'
  }
  return ms < 1000 ? t('command.millis', { n: ms }) : t('command.seconds', { n: (ms / 1000).toFixed(1) })
}

/** 操作人：用户名快照，代入租户的平台管理员注明「（平台代入）」 */
export function operatorText(c: CommandView): string {
  if (!c.createdByName) {
    return '—'
  }
  return c.impersonated ? t('command.impersonated', { name: c.createdByName }) : c.createdByName
}
