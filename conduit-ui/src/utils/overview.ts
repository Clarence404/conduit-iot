/** 首页总览的显示文案：死信原因的名称（词条 overview.deadReason.*，按当前语言）与摘要、在线率。 */
import type { DeadSummary } from '@/api/types'
import { i18n, t } from '@/i18n'

/** 死信原因的名称（当前语言）；词条里没有的原因原样显示 */
export function reasonLabel(reason: string): string {
  const key = `overview.deadReason.${reason}`
  return i18n.global.te(key) ? t(key) : reason
}

/**
 * 死信摘要：按条数从多到少（相同时按原因代码）列出「原因 条数」，以「 · 」连接；0 条为「无」；null（服务端读不到死信流）为「暂不可用」（文字按当前语言）。
 */
export function deadText(dead: DeadSummary | null): string {
  if (!dead) {
    return t('overview.deadUnavailable')
  }
  if (dead.total === 0) {
    return t('overview.deadNone')
  }
  return Object.entries(dead.byReason)
    .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
    .map(([reason, count]) => `${reasonLabel(reason)} ${count}`)
    .join(' · ')
}

/**
 * 在线率（整数百分比）：在线数未知时为 null；没有设备时为 0。
 * @param online 在线设备数（可能为 null）
 * @param total 设备总数
 */
export function onlineRate(online: number | null, total: number): number | null {
  if (online === null) {
    return null
  }
  if (total <= 0) {
    return 0
  }
  return Math.round((online / total) * 100)
}
