/**
 * 设备指令的显示文案：状态标签与颜色（spec 7.2）、轮询用的终态判断、回执 / 参数 / 耗时 / 操作人的紧凑文本。
 * 状态含义见 spec 5.3：TIMED_OUT 是「结果未知」而不是失败，之后的证据仍可能把它改写为成功或失败。
 */
import type { CommandStatus, CommandView } from '@/api/types'

/** el-tag 的颜色类型 */
export type TagType = 'success' | 'danger' | 'warning' | 'info' | 'primary'

/** 状态的显示：中文标签与 el-tag 颜色 */
export interface StatusMeta {
  label: string
  tagType: TagType
}

const STATUS: Record<CommandStatus, StatusMeta> = {
  PENDING: { label: '待发送', tagType: 'primary' },
  SENT: { label: '已发送', tagType: 'primary' },
  SUCCEEDED: { label: '成功', tagType: 'success' },
  FAILED: { label: '失败', tagType: 'danger' },
  TIMED_OUT: { label: '结果未知', tagType: 'warning' },
  NOT_SENT: { label: '未下发', tagType: 'info' },
}

const REASONS: Record<string, string> = {
  NO_SUBSCRIBER: '设备未订阅指令',
  EXPIRED_BEFORE_SEND: '发送前已过期',
  NO_DISPATCH_REPORT: '未收到发送报告',
  TAKEOVER_UNKNOWN: '接手后无法确认',
}

/** 原因代码的中文；未知代码原样返回 */
export function reasonText(reason: string): string {
  return REASONS[reason] ?? reason
}

/**
 * 状态的标签与颜色：NOT_SENT 带上原因（「未下发：设备未订阅指令」）；未知状态原样显示为灰色。
 * @param failureReason NOT_SENT / TIMED_OUT 的原因，可空
 */
export function statusMeta(status: CommandStatus, failureReason: string | null): StatusMeta {
  const meta = STATUS[status]
  if (!meta) {
    return { label: status, tagType: 'info' }
  }
  if (status === 'NOT_SENT' && failureReason) {
    return { label: `${meta.label}：${reasonText(failureReason)}`, tagType: meta.tagType }
  }
  return { ...meta }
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
    parts.push('设备判定已过期，未执行')
  } else if (c.replyCode !== null && c.replyCode !== undefined) {
    parts.push(`code ${c.replyCode}`)
    if (c.replyMessage) parts.push(c.replyMessage)
    const data = jsonText(c.replyData)
    if (data !== '—') parts.push(data)
  } else if (c.status === 'TIMED_OUT' && c.failureReason) {
    parts.push(reasonText(c.failureReason))
  }
  if (c.lateReply && c.replyCode !== null && c.replyCode !== undefined) {
    parts.push('超时后回执')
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
  return ms < 1000 ? `${ms} 毫秒` : `${(ms / 1000).toFixed(1)} 秒`
}

/** 操作人：用户名快照，代入租户的平台管理员注明「（平台代入）」 */
export function operatorText(c: CommandView): string {
  if (!c.createdByName) {
    return '—'
  }
  return c.impersonated ? `${c.createdByName}（平台代入）` : c.createdByName
}
