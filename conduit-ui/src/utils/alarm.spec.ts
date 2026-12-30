/**
 * utils/alarm 纯函数测试（V0.6-B spec 3.5、3.7、5）：时间线新事件的中文与图标、批量处理结果的汇总文案与跳过原因中文、
 * 恢复原因 MANUAL 显示「手工关闭」、按码点计长、错误码的中文提示、指派人显示名。
 */
import { describe, expect, it } from 'vitest'
import { AxiosError } from 'axios'
import {
  EVENT_ICONS,
  EVENT_LABELS,
  NOTIFY_STATUS_META,
  RULE_TYPE_LABELS,
  STATE_FILTER_OPTIONS,
  NOTIFY_EVENT_LABELS,
  SKIP_REASON_LABELS,
  alarmErrorMessage,
  codePointLength,
  handleSummary,
  manuallyClosed, recoverReasonText,
  userLabel,
} from './alarm'
import { setLocale } from '@/i18n'

function problem(status: number, code: string, detail = '服务端文案') {
  return new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
    status, data: { code, detail }, statusText: '', headers: {}, config: {} as never,
  } as never)
}

describe('utils/alarm', () => {
  it('labels the four new timeline events and gives each an icon', () => {
    expect(EVENT_LABELS.ASSIGNED).toBe('已指派')
    expect(EVENT_LABELS.UNASSIGNED).toBe('取消指派')
    expect(EVENT_LABELS.COMMENT).toBe('评论')
    expect(EVENT_LABELS.REOPENED).toBe('重新打开')
    for (const kind of ['ASSIGNED', 'UNASSIGNED', 'COMMENT', 'REOPENED'] as const) {
      expect(EVENT_ICONS[kind]).toBeTruthy()
    }
    expect(EVENT_ICONS.COMMENT).not.toBe(EVENT_ICONS.ASSIGNED)
    expect(NOTIFY_EVENT_LABELS.ASSIGNED).toBe('指派通知')
  })

  it('maps skip reasons to Chinese', () => {
    expect(SKIP_REASON_LABELS).toEqual({
      NOT_FOUND: '不存在或无权',
      CLOSED: '已关闭',
      NOT_CLOSED: '未关闭',
      ASSIGNEE_NO_ACCESS: '被指派人对该设备无权限',
    })
  })

  it('summarises a batch result with counts and grouped reasons', () => {
    expect(handleSummary({ changed: [1, 2], unchanged: [], skipped: [] })).toBe('成功 2 条，跳过 0 条')
    expect(
      handleSummary({
        changed: [1],
        unchanged: [4],
        skipped: [
          { id: 2, reason: 'CLOSED' },
          { id: 3, reason: 'CLOSED' },
          { id: 5, reason: 'ASSIGNEE_NO_ACCESS' },
        ],
      }),
    ).toBe('成功 1 条，无变化 1 条，跳过 3 条（已关闭 2 条、被指派人对该设备无权限 1 条）')
    expect(handleSummary({ changed: [], unchanged: [], skipped: [{ id: 9, reason: 'WHATEVER' }] })).toBe('成功 0 条，跳过 1 条（WHATEVER 1 条）')
  })

  it('counts an alarm as manually closed only while it is closed by someone', () => {
    expect(manuallyClosed({ state: 'CLOSED', closedByName: '管理员' })).toBe(true)
    expect(manuallyClosed({ state: 'CLOSED', closedByName: null })).toBe(false)
    expect(manuallyClosed({ state: 'UNACKED', closedByName: '管理员' })).toBe(false)
  })

  it('shows MANUAL as 手工关闭 and other reasons as they are', () => {
    expect(recoverReasonText('MANUAL')).toBe('手工关闭')
    expect(recoverReasonText('规则已删除')).toBe('规则已删除')
    expect(recoverReasonText(null)).toBe('—')
  })

  it('counts code points rather than UTF-16 units', () => {
    expect(codePointLength('abc')).toBe(3)
    expect(codePointLength('😀😀')).toBe(2)
    expect(codePointLength('')).toBe(0)
  })

  it('shows the backend detail for every alarm error code', () => {
    expect(alarmErrorMessage(problem(400, 'ASSIGNEE_NOT_FOUND', '指派的用户不存在或已停用'))).toBe('指派的用户不存在或已停用')
    expect(alarmErrorMessage(problem(409, 'TOO_MANY_COMMENTS', '每条告警最多 500 条评论'))).toBe('每条告警最多 500 条评论')
    expect(alarmErrorMessage(problem(400, 'TOO_MANY_IDS', '一次最多关闭 100 条告警'))).toBe('一次最多关闭 100 条告警')
    expect(alarmErrorMessage(problem(400, 'INVALID_REQUEST', '备注不能为空'))).toBe('备注不能为空')
  })

  it('labels a user by display name with the username', () => {
    expect(userLabel({ username: 'ops', displayName: '运维小王' })).toBe('运维小王（ops）')
    expect(userLabel({ username: 'ops', displayName: null })).toBe('ops')
    expect(userLabel(null)).toBe('—')
  })
})

describe('alarm labels follow the current language', () => {
  it('switches labels after import', () => {
    setLocale('en', { persist: false })
    expect(RULE_TYPE_LABELS.OFFLINE).toBe('Offline timeout')
    expect(STATE_FILTER_OPTIONS.map((o) => o.label)).toEqual(['Active and unacknowledged', 'Active only', 'Unacknowledged only', 'Closed', 'All'])
    expect(EVENT_LABELS.COMMENT).toBe('Comment')
    expect(NOTIFY_EVENT_LABELS.DIGEST).toBe('Digest notification')
    expect(NOTIFY_STATUS_META.MERGED.label).toBe('Merged')
    expect(SKIP_REASON_LABELS.NOT_CLOSED).toBe('Not closed')
    expect(recoverReasonText('MANUAL')).toBe('Closed manually')
    expect(userLabel({ username: 'ops', displayName: 'Ops' })).toBe('Ops (ops)')
    expect(alarmErrorMessage(problem(500, 'INTERNAL_ERROR', ''))).toBe('Request failed (500)')
    setLocale('zh-CN', { persist: false })
    expect(RULE_TYPE_LABELS.OFFLINE).toBe('离线超时')
  })
})
