/**
 * api/exports 测试（V0.6-B spec 4.5）：三个导出请求经 axios 实例以 Blob 下载并带浏览器时区 tz；
 * 文件名取 Content-Disposition 的 filename*（UTF-8 中文），回退 filename 与缺省名；X-Conduit-Partial: presence 标记；
 * 错误响应的 Blob 解析为 ProblemDetail 后抛出（problemCode 可用）；错误码中文提示；历史聚合行数预估与服务端同一公式。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { setLocale } from '@/i18n'
import { ElMessage } from 'element-plus'
import { useExport } from '@/composables/useExport'
import { AxiosError, AxiosHeaders } from 'axios'
import { http } from './client'
import { problemCode } from './errors'
import {
  browserTimeZone,
  estimateHistoryRows,
  exportAlarms,
  exportDevices,
  exportErrorMessage,
  exportHistory,
  filenameFromDisposition,
} from './exports'

vi.mock('./client', () => ({ http: { get: vi.fn() } }))

const ZH = '设备-20261216093000.csv'

function okResponse(headers: Record<string, string> = {}) {
  return {
    data: new Blob(['﻿a,b\r\n'], { type: 'text/csv' }),
    headers: { 'content-disposition': `attachment; filename*=UTF-8''${encodeURIComponent(ZH)}`, ...headers },
  }
}

/** 构造服务端以 Blob 返回的 ProblemDetail 错误 */
function blobError(status: number, body: Record<string, unknown>): AxiosError {
  const config = { headers: new AxiosHeaders() }
  return new AxiosError('fail', 'ERR_BAD_REQUEST', config, null, {
    status,
    statusText: '',
    headers: {},
    config,
    data: new Blob([JSON.stringify(body)], { type: 'application/problem+json' }),
  })
}

describe('api/exports', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(http.get).mockResolvedValue(okResponse())
  })

  it('downloads devices as a blob with the browser time zone', async () => {
    const file = await exportDevices({ productKey: 'pk1', online: true, siteCode: '' })
    expect(http.get).toHaveBeenCalledWith('/api/v1/device-exports', {
      params: { productKey: 'pk1', online: true, tz: browserTimeZone() },
      responseType: 'blob',
    })
    expect(file.filename).toBe(ZH)
    expect(file.partial).toBe(false)
    expect(file.blob).toBeInstanceOf(Blob)
  })

  it('marks the presence-partial header', async () => {
    vi.mocked(http.get).mockResolvedValue(okResponse({ 'x-conduit-partial': 'presence' }))
    expect((await exportDevices({})).partial).toBe(true)
  })

  it('exports alarms without paging params', async () => {
    await exportAlarms({ state: 'ALL', assignee: 'me', page: 3, size: 20, severity: undefined })
    expect(http.get).toHaveBeenCalledWith('/api/v1/alarms/export', {
      params: { state: 'ALL', assignee: 'me', tz: browserTimeZone() },
      responseType: 'blob',
    })
  })

  it('exports history with comma-joined properties and bucket', async () => {
    await exportHistory({ deviceKey: 'dk1', properties: ['pac', 'eday'], from: 1000, to: 61_000, bucket: '15m' })
    expect(http.get).toHaveBeenCalledWith('/api/v1/telemetry/history/export', {
      params: { deviceKey: 'dk1', properties: 'pac,eday', from: 1000, to: 61_000, bucket: '15m', tz: browserTimeZone() },
      responseType: 'blob',
    })
  })

  it('parses the problem detail out of an error blob', async () => {
    vi.mocked(http.get).mockRejectedValue(blobError(429, { status: 429, detail: '导出任务较多，请稍后重试', code: 'EXPORT_BUSY' }))
    const error = await exportDevices({}).catch((e: unknown) => e)
    expect(problemCode(error)).toBe('EXPORT_BUSY')
    expect(exportErrorMessage(error)).toBe('导出任务较多，请稍后重试')
  })

  it('maps export error codes to Chinese', async () => {
    vi.mocked(http.get).mockRejectedValue(
      blobError(400, { detail: '导出行数 60000 超过上限 50000，请缩小筛选范围', code: 'EXPORT_TOO_LARGE', total: 60000, limit: 50000 }),
    )
    const tooLarge = await exportAlarms({}).catch((e: unknown) => e)
    expect(exportErrorMessage(tooLarge)).toBe('超过导出上限（共 60,000 行，上限 50,000 行），请缩小范围')
    vi.mocked(http.get).mockRejectedValue(blobError(400, { detail: '时区不合法: X', code: 'INVALID_TIMEZONE' }))
    expect(exportErrorMessage(await exportAlarms({}).catch((e: unknown) => e))).toBe('浏览器时区无法识别，请检查系统时区设置')
    vi.mocked(http.get).mockRejectedValue(blobError(400, { detail: 'x', code: 'INVALID_BUCKET' }))
    expect(exportErrorMessage(await exportAlarms({}).catch((e: unknown) => e))).toBe('聚合粒度不合法，请重新选择')
    // 其他错误回退到服务端 detail
    vi.mocked(http.get).mockRejectedValue(blobError(404, { detail: '设备不存在', code: 'NOT_FOUND' }))
    expect(exportErrorMessage(await exportAlarms({}).catch((e: unknown) => e))).toBe('设备不存在')
  })

  it('falls back to the server detail when total / limit are missing', () => {
    const config = { headers: new AxiosHeaders() }
    const error = new AxiosError('x', 'ERR', config, null, {
      status: 400, statusText: '', headers: {}, config,
      data: { detail: '导出行数过多', code: 'EXPORT_TOO_LARGE' },
    })
    expect(exportErrorMessage(error)).toBe('导出行数过多')
  })

  it('reads the filename from Content-Disposition', () => {
    expect(filenameFromDisposition(`attachment; filename*=UTF-8''${encodeURIComponent('历史-dk 1-20261216.csv')}`, 'x.csv'))
      .toBe('历史-dk 1-20261216.csv')
    expect(filenameFromDisposition('attachment; filename="plain.csv"', 'x.csv')).toBe('plain.csv')
    expect(filenameFromDisposition('attachment; filename=bare.csv', 'x.csv')).toBe('bare.csv')
    // 编码损坏时回退 filename，再回退缺省名
    expect(filenameFromDisposition("attachment; filename*=UTF-8''%E8%ZZ; filename=\"a.csv\"", 'x.csv')).toBe('a.csv')
    expect(filenameFromDisposition(undefined, 'x.csv')).toBe('x.csv')
  })

  it('estimates aggregated rows with the server formula', () => {
    const MIN = 60_000
    // from 不在桶边界：多一个首桶
    expect(estimateHistoryRows(90_000, 3_600_000, '1m')).toBe(59)
    expect(estimateHistoryRows(0, 3_600_000, '1m')).toBe(60)
    expect(estimateHistoryRows(0, 3_600_001, '1m')).toBe(61)
    expect(estimateHistoryRows(0, 30 * 24 * 60 * MIN, '15m')).toBe(2880)
    expect(estimateHistoryRows(0, 30 * 24 * 60 * MIN, '1d')).toBe(30)
    expect(estimateHistoryRows(0, 3_600_000, 'raw')).toBeNull()
  })

  it('gives export messages in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(http.get).mockRejectedValue(blobError(400, { detail: 'x', code: 'EXPORT_TOO_LARGE', total: 60000, limit: 50000 }))
    expect(exportErrorMessage(await exportAlarms({}).catch((e: unknown) => e)))
      .toBe('Over the export limit (total rows: 60,000, limit: 50,000); narrow the range')
    vi.mocked(http.get).mockRejectedValue(blobError(400, { detail: 'x', code: 'INVALID_BUCKET' }))
    expect(exportErrorMessage(await exportAlarms({}).catch((e: unknown) => e))).toBe('Invalid granularity; select it again')
  })

  it('warns about partial presence columns in the current language', async () => {
    setLocale('en', { persist: false })
    const warning = vi.spyOn(ElMessage, 'warning').mockImplementation(() => ({ close: () => {} }))
    URL.createObjectURL = vi.fn(() => 'blob:x')
    URL.revokeObjectURL = vi.fn()
    const { run } = useExport()
    await run(async () => ({ blob: new Blob(['a']), filename: 'a.csv', partial: true }))
    expect(warning).toHaveBeenCalledWith('Online status is temporarily unavailable; the related columns are empty')
    warning.mockRestore()
  })

})
