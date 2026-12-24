/**
 * 在线轮换密钥的显示文案（纯函数，V0.4-B spec 7）：七种轮换状态的文字（词条 credential.*，调用时取得）与标签颜色、结束原因、是否进行中、剩余有效期、设备回执。
 * 界面只用这里的结果，不在组件里散落文案。
 */
import type { RotationState } from '@/api/types'
import type { TagType } from './commandStatus'
import { t } from '@/i18n'

/** 全部轮换状态，按生命周期排列 */
export const ROTATION_STATES: RotationState[] = ['PENDING', 'ACKED', 'COMPLETED', 'REJECTED', 'EXPIRED', 'CANCELLED', 'SUPERSEDED']

const STATE_TAGS: Record<RotationState, TagType> = {
  PENDING: 'primary',
  ACKED: 'primary',
  COMPLETED: 'success',
  REJECTED: 'danger',
  EXPIRED: 'warning',
  CANCELLED: 'info',
  SUPERSEDED: 'info',
}

/** 轮换状态的文字（按当前语言）与标签颜色；未知状态原样显示 */
export function rotationStateMeta(state: string): { label: string; tagType: TagType } {
  const tagType = STATE_TAGS[state as RotationState]
  return tagType ? { label: t(`credential.state.${state}`), tagType } : { label: state, tagType: 'info' }
}

/** 是否进行中（设备行上有待生效密钥）：只有 PENDING 与 ACKED */
export function isRotationActive(state: string): boolean {
  return state === 'PENDING' || state === 'ACKED'
}

const REASONS = ['DISPATCH_FAILED', 'RESET', 'RETIRED', 'DISABLED', 'NO_ACK', 'NO_RECONNECT']

/** 结束原因的文字；没有原因为「—」，未知代码原样返回 */
export function rotationReasonText(reason: string | null | undefined): string {
  if (!reason) return '—'
  return REASONS.includes(reason) ? t(`credential.reason.${reason}`) : reason
}

/**
 * 剩余有效期：「剩余 X 小时 Y 分」「剩余 Y 分」「不到 1 分钟」；已过截止为「已到期」，没有截止为「—」。
 * @param now 当前毫秒时间，测试可注入
 */
export function remainingText(expiresAt: string | null | undefined, now: number = Date.now()): string {
  if (!expiresAt) return '—'
  const ms = new Date(expiresAt).getTime() - now
  if (Number.isNaN(ms)) return '—'
  if (ms <= 0) return t('credential.expired')
  const minutes = Math.floor(ms / 60_000)
  if (minutes < 1) return t('credential.lessThanMinute')
  const h = Math.floor(minutes / 60)
  const m = minutes % 60
  return h > 0 ? t('credential.hoursMinutes', { h, m }) : t('credential.minutesLeft', { m })
}

/** 设备回执：「code message」；未确认为「—」 */
export function deviceReplyText(code: number | null | undefined, message: string | null | undefined): string {
  if (code === null || code === undefined) return '—'
  return message ? `${code} ${message}` : String(code)
}

/** 需要界面补充说明下一步的轮换错误码（V0.4-D：经网关接入的子设备不支持在线轮换）；没有映射时返回 null，调用方退回服务端 detail */
export function rotationErrorText(code: string | null): string | null {
  return code === 'SUB_DEVICE_VIA_GATEWAY' ? t('credential.viaGatewayError') : null
}
