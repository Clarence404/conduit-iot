/** commandStatus 的单元测试：各状态与原因的标签和颜色、终态判断、回执文案（-1 与超时后回执）、参数与耗时的显示 */
import { describe, expect, it } from 'vitest'
import type { CommandView } from '@/api/types'
import { durationText, isTerminal, jsonText, operatorText, replyText, statusMeta } from './commandStatus'

function command(patch: Partial<CommandView> = {}): CommandView {
  return {
    id: 'c-01',
    service: 'setValve',
    serviceName: '阀门控制',
    params: { open: true },
    status: 'SUCCEEDED',
    failureReason: null,
    createdByName: 'admin',
    impersonated: false,
    createdAt: '2026-11-25T08:00:00.000Z',
    sentAt: '2026-11-25T08:00:00.100Z',
    finishedAt: '2026-11-25T08:00:01.500Z',
    expiresAt: '2026-11-25T08:00:10.000Z',
    replyCode: 0,
    replyMessage: null,
    replyData: null,
    lateReply: false,
    ...patch,
  }
}

describe('statusMeta', () => {
  it('labels every status with its color', () => {
    expect(statusMeta('SUCCEEDED', null)).toEqual({ label: '成功', tagType: 'success' })
    expect(statusMeta('FAILED', null)).toEqual({ label: '失败', tagType: 'danger' })
    expect(statusMeta('TIMED_OUT', 'NO_DISPATCH_REPORT')).toEqual({ label: '结果未知', tagType: 'warning' })
    expect(statusMeta('PENDING', null)).toEqual({ label: '待发送', tagType: 'primary' })
    expect(statusMeta('SENT', null)).toEqual({ label: '已发送', tagType: 'primary' })
  })

  it('shows the reason of NOT_SENT in Chinese', () => {
    expect(statusMeta('NOT_SENT', 'NO_SUBSCRIBER')).toEqual({ label: '未下发：设备未订阅指令', tagType: 'info' })
    expect(statusMeta('NOT_SENT', 'EXPIRED_BEFORE_SEND')).toEqual({ label: '未下发：发送前已过期', tagType: 'info' })
    expect(statusMeta('NOT_SENT', null)).toEqual({ label: '未下发', tagType: 'info' })
    expect(statusMeta('NOT_SENT', 'SOMETHING_NEW').label).toBe('未下发：SOMETHING_NEW')
  })

  it('keeps an unknown status as it is', () => {
    expect(statusMeta('WHATEVER' as never, null)).toEqual({ label: 'WHATEVER', tagType: 'info' })
  })
})

describe('isTerminal', () => {
  it('treats SUCCEEDED, FAILED, NOT_SENT and TIMED_OUT as terminal for polling', () => {
    expect(isTerminal('SUCCEEDED')).toBe(true)
    expect(isTerminal('FAILED')).toBe(true)
    expect(isTerminal('NOT_SENT')).toBe(true)
    expect(isTerminal('TIMED_OUT')).toBe(true)
    expect(isTerminal('PENDING')).toBe(false)
    expect(isTerminal('SENT')).toBe(false)
  })
})

describe('replyText', () => {
  it('is a dash before any reply, and explains the TIMED_OUT reason', () => {
    expect(replyText(command({ status: 'SENT', replyCode: null, finishedAt: null }))).toBe('—')
    expect(replyText(command({ status: 'TIMED_OUT', failureReason: 'NO_DISPATCH_REPORT', replyCode: null }))).toBe(
      '未收到发送报告',
    )
    expect(replyText(command({ status: 'TIMED_OUT', failureReason: 'TAKEOVER_UNKNOWN', replyCode: null }))).toBe(
      '接手后无法确认',
    )
  })

  it('shows code, message and data compactly', () => {
    expect(replyText(command({ replyCode: 0 }))).toBe('code 0')
    expect(replyText(command({ status: 'FAILED', replyCode: 2, replyMessage: '自检未通过（演示）' }))).toBe(
      'code 2 · 自检未通过（演示）',
    )
    expect(replyText(command({ replyCode: 0, replyData: { valve: 'open' } }))).toBe('code 0 · {"valve":"open"}')
  })

  it('explains code -1 and marks a late reply', () => {
    expect(replyText(command({ status: 'FAILED', replyCode: -1, replyMessage: 'expired' }))).toBe('设备判定已过期，未执行')
    expect(replyText(command({ replyCode: 0, lateReply: true }))).toBe('code 0 · 超时后回执')
  })
})

describe('display helpers', () => {
  it('renders params as a JSON one-liner and empty objects as a dash', () => {
    expect(jsonText({ open: true, percent: 80 })).toBe('{"open":true,"percent":80}')
    expect(jsonText({})).toBe('—')
    expect(jsonText(null)).toBe('—')
    expect(jsonText(undefined)).toBe('—')
  })

  it('measures from creation to finish', () => {
    expect(durationText(command())).toBe('1.5 秒')
    expect(durationText(command({ finishedAt: '2026-11-25T08:00:00.320Z' }))).toBe('320 毫秒')
    expect(durationText(command({ finishedAt: null }))).toBe('—')
  })

  it('notes impersonation in the operator column', () => {
    expect(operatorText(command())).toBe('admin')
    expect(operatorText(command({ createdByName: 'sysadmin', impersonated: true }))).toBe('sysadmin（平台代入）')
    expect(operatorText(command({ createdByName: null }))).toBe('—')
  })
})
