/** credential 的单元测试：轮换状态与原因中文、是否进行中、剩余有效期、设备回执与设备状态标签。 */
import { describe, expect, it } from 'vitest'
import { deviceReplyText, isRotationActive, remainingText, rotationErrorText, rotationReasonText, rotationStateMeta, ROTATION_STATES } from './credential'

describe('credential helpers', () => {
  it('labels all seven rotation states in Chinese', () => {
    expect(ROTATION_STATES.map((s) => rotationStateMeta(s).label)).toEqual([
      '等待确认',
      '已保存待重连',
      '已完成',
      '设备拒绝',
      '已过期',
      '已取消',
      '已被取代',
    ])
    expect(rotationStateMeta('COMPLETED').tagType).toBe('success')
    expect(rotationStateMeta('REJECTED').tagType).toBe('danger')
  })

  it('treats only PENDING and ACKED as in progress', () => {
    expect(isRotationActive('PENDING')).toBe(true)
    expect(isRotationActive('ACKED')).toBe(true)
    expect(isRotationActive('COMPLETED')).toBe(false)
    expect(isRotationActive('CANCELLED')).toBe(false)
  })

  it('translates the end reasons and falls back to the code', () => {
    expect(rotationReasonText('DISPATCH_FAILED')).toBe('下发失败')
    expect(rotationReasonText('RESET')).toBe('已重置密钥')
    expect(rotationReasonText('RETIRED')).toBe('设备已退役')
    expect(rotationReasonText('DISABLED')).toBe('设备已停用')
    expect(rotationReasonText('NO_ACK')).toBe('设备未确认')
    expect(rotationReasonText('NO_RECONNECT')).toBe('设备未用新密钥重连')
    expect(rotationReasonText('X_NEW')).toBe('X_NEW')
    expect(rotationReasonText(null)).toBe('—')
  })

  it('formats the remaining validity', () => {
    const now = Date.UTC(2026, 11, 4, 0, 0, 0)
    expect(remainingText('2026-12-04T23:30:00Z', now)).toBe('剩余 23 小时 30 分')
    expect(remainingText('2026-12-04T00:01:30Z', now)).toBe('剩余 1 分')
    expect(remainingText('2026-12-04T00:00:20Z', now)).toBe('不到 1 分钟')
    expect(remainingText('2026-12-03T23:00:00Z', now)).toBe('已到期')
    expect(remainingText(null, now)).toBe('—')
  })

  it('shows the device reply code and message', () => {
    expect(deviceReplyText(0, null)).toBe('0')
    expect(deviceReplyText(1, '设备不支持在线轮换')).toBe('1 设备不支持在线轮换')
    expect(deviceReplyText(null, null)).toBe('—')
  })
})

describe('rotationErrorText (V0.4-D)', () => {
  it('explains sub-devices behind a gateway cannot be rotated online and ignores other codes', () => {
    expect(rotationErrorText('SUB_DEVICE_VIA_GATEWAY')).toContain('网关')
    expect(rotationErrorText('DEVICE_OFFLINE')).toBeNull()
  })
})
