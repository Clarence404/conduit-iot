/**
 * CSV 导出接口（V0.6-B spec 4）：设备 /api/v1/device-exports、告警 /api/v1/alarms/export、单设备历史 /api/v1/telemetry/history/export。
 * 一律经共用的 axios 实例以 responseType: 'blob' 下载（fetchFile，V0.6-C 报表运行文件也用它）：令牌在请求头、过期时自动刷新重试（不能用 window.open）。
 * 参数与对应列表接口相同（不分页），另带浏览器时区 tz；文件名取 Content-Disposition 的 filename*（UTF-8 百分号编码）。
 * 错误响应体也是 Blob：解析为 ProblemDetail 后写回 error.response.data 再抛出，调用方照常用 problemCode / problemMessage，
 * 或用 exportErrorMessage 得到按错误码的中文提示。
 */
import { isAxiosError, type AxiosResponse } from 'axios'
import { http } from './client'
import { problemBody, problemCode, problemMessage } from './errors'
import { intlLocale, t } from '@/i18n'
import type { AlarmQuery } from './alarms'
import type { DeviceFilterParams } from '@/utils/deviceFilters'
import type { ScopeParams } from '@/utils/orgScope'

/** 设备、告警导出的行数上限（与服务端 conduit.export.max-rows 缺省值一致） */
export const EXPORT_MAX_ROWS = 50_000
/** 历史导出的行数上限 */
export const HISTORY_EXPORT_MAX_ROWS = 200_000

/** 历史导出粒度：raw 为原始数据，其余为聚合桶宽（原点 1970、对齐 UTC） */
export type HistoryBucket = 'raw' | '1m' | '5m' | '15m' | '1h' | '1d'

/** 粒度选项，顺序即界面顺序；ms 为桶宽毫秒，原始为 null（显示名取词条 historyExport.bucket） */
export const HISTORY_BUCKETS: readonly { value: HistoryBucket; ms: number | null }[] = [
  { value: 'raw', ms: null },
  { value: '1m', ms: 60_000 },
  { value: '5m', ms: 5 * 60_000 },
  { value: '15m', ms: 15 * 60_000 },
  { value: '1h', ms: 3_600_000 },
  { value: '1d', ms: 86_400_000 },
]

/** 下载得到的文件；partial 为响应头 X-Conduit-Partial: presence（在线与最近上报两列为空） */
export interface ExportFile {
  blob: Blob
  filename: string
  partial: boolean
}

/** 设备导出参数：同设备列表的筛选与范围（不分页） */
export type DeviceExportQuery = DeviceFilterParams & ScopeParams & { sort?: 'name' }

/** 告警导出参数：同告警列表（分页参数被忽略） */
export type AlarmExportQuery = AlarmQuery

/** 历史导出参数；from / to 为毫秒，跨度 1 分钟～30 天 */
export interface HistoryExportParams {
  deviceKey: string
  properties: string[]
  from: number
  to: number
  bucket: HistoryBucket
}

/** 浏览器时区（IANA 名称，如 Asia/Shanghai），作为导出的 tz 参数 */
export function browserTimeZone(): string {
  return Intl.DateTimeFormat().resolvedOptions().timeZone
}

/**
 * 从 Content-Disposition 取文件名：优先 filename*=UTF-8''<百分号编码>，其次 filename="…"（或不带引号），都没有或解码失败时用 fallback。
 */
export function filenameFromDisposition(header: string | undefined | null, fallback: string): string {
  if (!header) return fallback
  const star = /filename\*\s*=\s*([^']*)'[^']*'([^;]+)/i.exec(header)
  if (star) {
    try {
      const name = decodeURIComponent(star[2].trim().replace(/^"|"$/g, ''))
      if (name) return name
    } catch {
      // 编码损坏：回退到 filename
    }
  }
  const plain = /filename\s*=\s*("([^"]*)"|[^;]+)/i.exec(header)
  const name = plain ? (plain[2] ?? plain[1]).trim() : ''
  return name || fallback
}

/**
 * 聚合导出的预估行数，与服务端 HistoryExporter.estimateBuckets 同一公式：⌈(to − 向下对齐到桶的 from) ÷ 桶宽⌉
 * （from 不在桶边界时多一个首桶）。原始粒度无法预估，返回 null。
 */
export function estimateHistoryRows(from: number, to: number, bucket: HistoryBucket): number | null {
  const width = HISTORY_BUCKETS.find((b) => b.value === bucket)?.ms ?? null
  if (width === null) return null
  const first = Math.floor(from / width) * width
  return Math.ceil((to - first) / width)
}

/** 行数的千分位写法，如 60000 →「60,000」 */
export function formatRows(n: number): string {
  return n.toLocaleString(intlLocale())
}

/** 超过上限的统一提示 */
export function tooLargeMessage(total: number, limit: number): string {
  return t('csvExport.tooLarge', { total: formatRows(total), limit: formatRows(limit) })
}

/**
 * 导出失败的中文提示：EXPORT_TOO_LARGE 带行数与上限、EXPORT_BUSY、INVALID_TIMEZONE、INVALID_BUCKET 按码给出，
 * 其他错误（含 HISTORY_SCAN_LIMIT、404、503）用服务端 detail。
 */
export function exportErrorMessage(error: unknown): string {
  switch (problemCode(error)) {
    case 'EXPORT_TOO_LARGE': {
      const body = problemBody(error)
      if (typeof body?.total === 'number' && typeof body?.limit === 'number') return tooLargeMessage(body.total, body.limit)
      return problemMessage(error)
    }
    case 'EXPORT_BUSY':
      return t('csvExport.busy')
    case 'INVALID_TIMEZONE':
      return t('csvExport.invalidTimezone')
    case 'INVALID_BUCKET':
      return t('csvExport.invalidBucket')
    default:
      return problemMessage(error)
  }
}

/** 读取 Blob 的文本（jsdom 等环境没有 Blob.text 时用 FileReader） */
function blobText(blob: Blob): Promise<string> {
  if (typeof blob.text === 'function') return blob.text()
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(String(reader.result ?? ''))
    reader.onerror = () => reject(reader.error)
    reader.readAsText(blob)
  })
}

/** 错误响应体是 Blob 时尽量解析为 JSON 并写回 error.response.data（解析失败保持原样，提示退回「请求失败（状态码）」） */
async function unwrapBlobError(error: unknown): Promise<never> {
  if (isAxiosError(error) && error.response && error.response.data instanceof Blob) {
    try {
      error.response.data = JSON.parse(await blobText(error.response.data)) as unknown
    } catch {
      error.response.data = null
    }
  }
  throw error
}

/** 去掉空值与分页参数 */
function cleanParams(query: object): Record<string, unknown> {
  return Object.fromEntries(
    Object.entries(query).filter(([k, v]) => v !== undefined && v !== null && v !== '' && k !== 'page' && k !== 'size'),
  )
}

/** 发出导出请求并整理结果（带浏览器时区 tz） */
function download(url: string, params: Record<string, unknown>, fallbackName: string): Promise<ExportFile> {
  return fetchFile(url, { ...params, tz: browserTimeZone() }, fallbackName)
}

/**
 * 经共用的 axios 实例以 Blob 下载一个文件（令牌在请求头、过期自动刷新），文件名取 Content-Disposition，取不到用 fallbackName；
 * 错误响应体解析为 ProblemDetail 后抛出。导出与报表运行文件（V0.6-C）共用。
 * @param params 查询参数，原样发送（不自动加 tz）
 */
export async function fetchFile(url: string, params: Record<string, unknown>, fallbackName: string): Promise<ExportFile> {
  let res: AxiosResponse<Blob>
  try {
    res = await http.get<Blob>(url, { params, responseType: 'blob' })
  } catch (e) {
    return unwrapBlobError(e)
  }
  const headers = res.headers as Record<string, unknown>
  const disposition = headers['content-disposition']
  return {
    blob: res.data,
    filename: filenameFromDisposition(typeof disposition === 'string' ? disposition : null, fallbackName),
    partial: headers['x-conduit-partial'] === 'presence',
  }
}

/** 导出设备（按当前已应用的筛选）；权限 device.read */
export function exportDevices(query: DeviceExportQuery): Promise<ExportFile> {
  return download('/api/v1/device-exports', cleanParams(query), t('csvExport.devicesFile'))
}

/** 导出告警（按当前已应用的筛选）；权限 alarm.read */
export function exportAlarms(query: AlarmExportQuery): Promise<ExportFile> {
  return download('/api/v1/alarms/export', cleanParams(query), t('csvExport.alarmsFile'))
}

/** 导出单设备历史；权限 telemetry.history.read */
export function exportHistory(p: HistoryExportParams): Promise<ExportFile> {
  return download(
    '/api/v1/telemetry/history/export',
    { deviceKey: p.deviceKey, properties: p.properties.join(','), from: p.from, to: p.to, bucket: p.bucket },
    t('csvExport.historyFile', { key: p.deviceKey }),
  )
}
