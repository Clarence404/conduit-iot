/**
 * 在线轮换密钥的显示文案（纯函数，V0.4-B spec 7）：七种轮换状态的中文与标签颜色、结束原因、是否进行中、剩余有效期、设备回执。
 * 界面只用这里的结果，不在组件里散落文案。
 */
import type { RotationState } from '@/api/types'
import type { TagType } from './commandStatus'

/** 全部轮换状态，按生命周期排列 */
export const ROTATION_STATES: RotationState[] = ['PENDING', 'ACKED', 'COMPLETED', 'REJECTED', 'EXPIRED', 'CANCELLED', 'SUPERSEDED']

const STATE: Record<RotationState, { label: string; tagType: TagType }> = {
  PENDING: { label: '等待确认', tagType: 'primary' },
  ACKED: { label: '已保存待重连', tagType: 'primary' },
  COMPLETED: { label: '已完成', tagType: 'success' },
  REJECTED: { label: '设备拒绝', tagType: 'danger' },
  EXPIRED: { label: '已过期', tagType: 'warning' },
  CANCELLED: { label: '已取消', tagType: 'info' },
  SUPERSEDED: { label: '已被取代', tagType: 'info' },
}

/** 轮换状态的中文与标签颜色；未知状态原样显示 */
export function rotationStateMeta(state: string): { label: string; tagType: TagType } {
  return STATE[state as RotationState] ?? { label: state, tagType: 'info' }
}

/** 是否进行中（设备行上有待生效密钥）：只有 PENDING 与 ACKED */
export function isRotationActive(state: string): boolean {
  return state === 'PENDING' || state === 'ACKED'
}

const REASONS: Record<string, string> = {
  DISPATCH_FAILED: '下发失败',
  RESET: '已重置密钥',
  RETIRED: '设备已退役',
  DISABLED: '设备已停用',
  NO_ACK: '设备未确认',
  NO_RECONNECT: '设备未用新密钥重连',
}

/** 结束原因的中文；没有原因为「—」，未知代码原样返回 */
export function rotationReasonText(reason: string | null | undefined): string {
  if (!reason) return '—'
  return REASONS[reason] ?? reason
}

/**
 * 剩余有效期：「剩余 X 小时 Y 分」「剩余 Y 分」「不到 1 分钟」；已过截止为「已到期」，没有截止为「—」。
 * @param now 当前毫秒时间，测试可注入
 */
export function remainingText(expiresAt: string | null | undefined, now: number = Date.now()): string {
  if (!expiresAt) return '—'
  const ms = new Date(expiresAt).getTime() - now
  if (Number.isNaN(ms)) return '—'
  if (ms <= 0) return '已到期'
  const minutes = Math.floor(ms / 60_000)
  if (minutes < 1) return '不到 1 分钟'
  const h = Math.floor(minutes / 60)
  const m = minutes % 60
  return h > 0 ? `剩余 ${h} 小时 ${m} 分` : `剩余 ${m} 分`
}

/** 设备回执：「code message」；未确认为「—」 */
export function deviceReplyText(code: number | null | undefined, message: string | null | undefined): string {
  if (code === null || code === undefined) return '—'
  return message ? `${code} ${message}` : String(code)
}

/** 轮换发起接口的错误码中文（V0.4-D：经网关接入的子设备不支持在线轮换）；没有映射时返回 null，调用方退回服务端 detail */
export function rotationErrorText(code: string | null): string | null {
  return code === 'SUB_DEVICE_VIA_GATEWAY' ? '子设备经网关接入，不支持在线轮换密钥；如需更换请用「重置密钥」，或轮换其所属网关的密钥' : null
}
