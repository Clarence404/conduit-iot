/**
 * utils/report 测试（V0.6-C spec 4.1、9.3、11）：频率文案、运行状态与原因中文、计划停用原因中文、时区列表（去掉 Etc/* 与 GMT、补 UTC）、
 * 未结束运行判断、错误码中文提示与版本冲突读取。
 */
import { describe, expect, it } from 'vitest'
import { AxiosError, AxiosHeaders } from 'axios'
import { setLocale } from '@/i18n'
import {
  disabledReasonText,
  FREQUENCY_OPTIONS,
  REPORT_TYPE_LABELS,
  SEVERITY_OPTIONS,
  frequencyText,
  reportErrorMessage,
  reportTimeZones,
  reportVersionConflict,
  runReasonText,
  runStateText,
  runUnfinished,
  scopeText,
} from './report'

function apiError(status: number, body: Record<string, unknown>): AxiosError {
  const config = { headers: new AxiosHeaders() }
  return new AxiosError('fail', 'ERR_BAD_REQUEST', config, null, { status, statusText: '', headers: {}, config, data: body })
}

describe('utils/report', () => {
  it('frequencyText', () => {
    expect(frequencyText({ frequency: 'WEEKLY', weekday: 1, sendTime: '08:00', timezone: 'Asia/Shanghai' })).toBe('每周一 08:00 · Asia/Shanghai')
    expect(frequencyText({ frequency: 'WEEKLY', weekday: 7, sendTime: '09:30', timezone: 'UTC' })).toBe('每周日 09:30 · UTC')
    expect(frequencyText({ frequency: 'DAILY', weekday: null, sendTime: '08:00', timezone: 'Asia/Shanghai' })).toBe('每天 08:00 · Asia/Shanghai')
    expect(frequencyText({ frequency: 'MONTHLY', weekday: null, sendTime: '07:05', timezone: 'Europe/Berlin' })).toBe('每月 1 日 07:05 · Europe/Berlin')
  })

  it('reportTimeZones drops Etc/* and GMT, keeps UTC and Asia/Shanghai', () => {
    const zones = reportTimeZones()
    expect(zones).not.toContain('Etc/GMT-8')
    expect(zones).not.toContain('GMT')
    expect(zones.some((z) => z.startsWith('Etc/'))).toBe(false)
    expect(zones).toContain('UTC')
    expect(zones).toContain('Asia/Shanghai')
    expect(new Set(zones).size).toBe(zones.length)
  })

  it('runStateText and runReasonText in Chinese', () => {
    expect(['PENDING', 'GENERATING', 'READY', 'SENT', 'FAILED', 'SKIPPED'].map((s) => runStateText(s as never))).toEqual([
      '等待生成', '生成中', '待发送', '已发送', '失败', '已跳过',
    ])
    expect(runReasonText('NO_RECIPIENTS')).toBe('没有收件人')
    expect(runReasonText('MAIL_EXPIRED')).toBe('超过发送时限，未发送')
    expect(runReasonText('TOO_LARGE')).toContain('超过上限')
    expect(runReasonText(null)).toBe('')
    expect(runReasonText('SOMETHING_NEW')).toBe('SOMETHING_NEW')
  })

  it('disabledReasonText', () => {
    expect(disabledReasonText('NO_OWNER')).toBe('演示计划，启用后以启用者为负责人')
    expect(disabledReasonText('OWNER_DISABLED')).toBe('负责人已停用')
    expect(disabledReasonText('OWNER_NO_ACCESS')).toBe('负责人已无权限')
    expect(disabledReasonText('SCOPE_NOT_FOUND')).toBe('范围已不存在')
    expect(disabledReasonText('INVALID_RULE')).toBe('定时规则无效，请编辑后启用')
    expect(disabledReasonText(null)).toBe('')
  })

  it('runUnfinished', () => {
    expect(runUnfinished({ state: 'PENDING' }, true)).toBe(true)
    expect(runUnfinished({ state: 'GENERATING' }, false)).toBe(true)
    expect(runUnfinished({ state: 'READY' }, true)).toBe(true)
    // 没配邮件通道时 READY 不会再变，不算未结束
    expect(runUnfinished({ state: 'READY' }, false)).toBe(false)
    expect(runUnfinished({ state: 'SENT' }, true)).toBe(false)
  })

  it('scopeText', () => {
    expect(scopeText({ type: 'TENANT', code: null, name: null })).toBe('全租户')
    expect(scopeText({ type: 'SITE', code: 's1', name: '东区' })).toBe('站点：东区')
    expect(scopeText({ type: 'PROJECT', code: 'p1', name: null })).toBe('项目：p1')
  })

  it('reportErrorMessage maps codes to Chinese', () => {
    expect(reportErrorMessage(apiError(409, { code: 'TOO_MANY_SCHEDULES', detail: 'x' }))).toContain('50')
    expect(reportErrorMessage(apiError(409, { code: 'REPORT_RUN_IN_PROGRESS', detail: 'x' }))).toContain('正在生成')
    // 与服务端 detail 同义的码直接显示 detail
    for (const code of ['REPORT_OWNER_MISSING', 'REPORT_SCHEDULE_DISABLED', 'REPORT_NAME_EXISTS', 'SCOPE_NOT_FOUND', 'REPORT_FILE_UNAVAILABLE']) {
      expect(reportErrorMessage(apiError(409, { code, detail: '服务端说明' }))).toBe('服务端说明')
    }
    expect(reportErrorMessage(apiError(400, { code: 'INVALID_TIMEZONE', detail: 'x' }))).toContain('时区')
    expect(reportErrorMessage(apiError(409, { code: 'SCOPE_IN_USE', detail: '有 2 个仪表盘、报表计划或数据推送以此为范围' }))).toBe('有 2 个仪表盘、报表计划或数据推送以此为范围')
    expect(reportErrorMessage(apiError(400, { code: 'INVALID_REPORT_PARAMS', detail: '测点不存在', path: 'params.properties[0]' }))).toBe('测点不存在')
  })

  it('reportVersionConflict reads version and updatedByName', () => {
    expect(reportVersionConflict(apiError(409, { code: 'REPORT_VERSION_CONFLICT', version: 4, updatedByName: '张三' }))).toEqual({ version: 4, updatedByName: '张三' })
    expect(reportVersionConflict(apiError(409, { code: 'REPORT_NAME_EXISTS' }))).toBeNull()
  })
})

describe('report labels and locale', () => {
  it('labels follow locale after switch', () => {
    expect(REPORT_TYPE_LABELS.TELEMETRY).toBe('遥测')
    setLocale('en', { persist: false })
    expect(REPORT_TYPE_LABELS.TELEMETRY).toBe('Telemetry')
    expect(SEVERITY_OPTIONS[0].label).toBe('Critical')
    expect(FREQUENCY_OPTIONS[1].label).toBe('Weekly')
    expect(frequencyText({ frequency: 'MONTHLY', weekday: null, sendTime: '07:05', timezone: 'UTC' })).toBe('Monthly on day 1 07:05 · UTC')
    expect(scopeText({ type: 'SITE', code: 's1', name: '东区' })).toBe('Site: 东区')
    expect(runStateText('SKIPPED')).toBe('Skipped')
    expect(reportErrorMessage(apiError(409, { code: 'REPORT_RUN_IN_PROGRESS', detail: 'x' }))).toContain('try again later')
  })
})

