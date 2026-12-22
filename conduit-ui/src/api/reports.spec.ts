/**
 * api/reports 测试（V0.6-C spec 9）：各端点的方法、路径与参数；运行文件经 axios 以 Blob 下载（不带 tz），
 * 文件名取 Content-Disposition 的 filename*，错误 Blob 解析为 ProblemDetail 后抛出。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { AxiosError, AxiosHeaders } from 'axios'
import { http } from './client'
import { problemCode } from './errors'
import {
  createReportSchedule,
  deleteReportSchedule,
  disableReportSchedule,
  downloadReportRun,
  enableReportSchedule,
  getReportSchedule,
  listReportRuns,
  listReportSchedules,
  reportRecipientCandidates,
  runReportNow,
  updateReportSchedule,
  type ReportScheduleInput,
} from './reports'

vi.mock('./client', () => ({ http: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() } }))

const input: ReportScheduleInput = {
  name: '日报', description: null, type: 'DEVICE_STATUS', params: {}, scope: { type: 'TENANT' },
  frequency: 'DAILY', weekday: null, sendTime: '08:00', timezone: 'Asia/Shanghai', recipients: [], extraEmails: [],
}

describe('api/reports', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(http.get).mockResolvedValue({ data: { items: [], total: 0 } })
    vi.mocked(http.post).mockResolvedValue({ data: { id: 1 } })
    vi.mocked(http.put).mockResolvedValue({ data: { id: 1 } })
    vi.mocked(http.delete).mockResolvedValue({ data: null })
  })

  it('lists schedules without empty filters', async () => {
    await listReportSchedules({ keyword: '', type: 'TELEMETRY', enabled: false, page: 2, size: 10 })
    expect(http.get).toHaveBeenCalledWith('/api/v1/report-schedules', { params: { type: 'TELEMETRY', enabled: false, page: 2, size: 10 } })
  })

  it('calls the schedule endpoints', async () => {
    await getReportSchedule(3)
    expect(http.get).toHaveBeenCalledWith('/api/v1/report-schedules/3')
    await createReportSchedule(input)
    expect(http.post).toHaveBeenCalledWith('/api/v1/report-schedules', input)
    await updateReportSchedule(3, { ...input, expectedVersion: 2 })
    expect(http.put).toHaveBeenCalledWith('/api/v1/report-schedules/3', { ...input, expectedVersion: 2 })
    await deleteReportSchedule(3)
    expect(http.delete).toHaveBeenCalledWith('/api/v1/report-schedules/3')
    await enableReportSchedule(3)
    expect(http.post).toHaveBeenCalledWith('/api/v1/report-schedules/3/enable')
    await disableReportSchedule(3)
    expect(http.post).toHaveBeenCalledWith('/api/v1/report-schedules/3/disable')
    await runReportNow(3)
    expect(http.post).toHaveBeenCalledWith('/api/v1/report-schedules/3/run')
  })

  it('lists runs and recipient candidates', async () => {
    await listReportRuns(3, 1, 10)
    expect(http.get).toHaveBeenCalledWith('/api/v1/report-schedules/3/runs', { params: { page: 1, size: 10 } })
    await reportRecipientCandidates({ type: 'ALARM_SUMMARY', scopeType: 'SITE', scopeCode: 's1', keyword: '' })
    expect(http.get).toHaveBeenCalledWith('/api/v1/report-schedules/recipients', {
      params: { type: 'ALARM_SUMMARY', scopeType: 'SITE', scopeCode: 's1' },
    })
  })

  it('downloads a run file as a blob with the server file name', async () => {
    const name = '日报-2026-12-15.csv'
    vi.mocked(http.get).mockResolvedValue({
      data: new Blob(['﻿a\r\n']),
      headers: { 'content-disposition': `attachment; filename*=UTF-8''${encodeURIComponent(name)}` },
    })
    const file = await downloadReportRun(7)
    expect(http.get).toHaveBeenCalledWith('/api/v1/report-runs/7/file', { params: {}, responseType: 'blob' })
    expect(file.filename).toBe(name)
    expect(file.blob).toBeInstanceOf(Blob)
  })

  it('unwraps a blob error into a ProblemDetail', async () => {
    const config = { headers: new AxiosHeaders() }
    vi.mocked(http.get).mockRejectedValue(
      new AxiosError('fail', 'ERR_BAD_REQUEST', config, null, {
        status: 409, statusText: '', headers: {}, config,
        data: new Blob([JSON.stringify({ code: 'REPORT_FILE_UNAVAILABLE', detail: '该运行没有可下载的文件' })]),
      }),
    )
    const err = await downloadReportRun(7).catch((e: unknown) => e)
    expect(problemCode(err)).toBe('REPORT_FILE_UNAVAILABLE')
  })
})
