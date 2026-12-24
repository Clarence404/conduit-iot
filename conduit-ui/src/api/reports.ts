/**
 * 报表计划 REST 调用与类型（V0.6-C spec 9，与服务端 ReportDtos 一致）：计划的分页列表、详情、创建、整体修改、删除、启用、停用、
 * 立即运行，运行记录分页（顶层带 channelConfigured），收件人候选，运行文件下载。
 * 读需要 report.read；写与收件人候选需要 report.manage（候选人按写请求处理，只读模式 403）；下载另需运行快照范围上类型的数据权限
 * （运行视图 canDownload，已含「有文件」判断）。
 * 错误码：400 UNKNOWN_FIELD / INVALID_REQUEST（带 path）/ INVALID_TIMEZONE / INVALID_REPORT_PARAMS（带 path）/ INVALID_EMAIL /
 * TOO_MANY_RECIPIENTS / RECIPIENT_NOT_FOUND，404 SCOPE_NOT_FOUND，409 REPORT_VERSION_CONFLICT（带 version、updatedByName）/
 * REPORT_NAME_EXISTS / TOO_MANY_SCHEDULES / REPORT_RUN_IN_PROGRESS / REPORT_OWNER_MISSING / REPORT_SCHEDULE_DISABLED / REPORT_FILE_UNAVAILABLE；
 * 中文提示见 utils/report.reportErrorMessage。
 */
import { http } from './client'
import { t } from '@/i18n'
import { fetchFile, type ExportFile } from './exports'
import type { AlarmSeverity } from './alarms'
import type { DashboardScopeInput, DashboardScopeView } from './dashboards'
import type { PageView } from './types'

/** 报表类型：告警汇总、设备状态（生成时刻快照）、遥测 */
export type ReportType = 'ALARM_SUMMARY' | 'DEVICE_STATUS' | 'TELEMETRY'
/** 频率：日报、周报（指定星期）、月报（每月 1 日） */
export type ReportFrequency = 'DAILY' | 'WEEKLY' | 'MONTHLY'
/** 运行状态：等待生成 → 生成中 → 待发送 → 已发送；失败与已跳过为终态 */
export type RunState = 'PENDING' | 'GENERATING' | 'READY' | 'SENT' | 'FAILED' | 'SKIPPED'
/** 运行原因（spec 9.3） */
export type RunReason =
  | 'NO_RECIPIENTS'
  | 'TOO_LARGE'
  | 'OWNER_DISABLED'
  | 'OWNER_NO_ACCESS'
  | 'TENANT_DISABLED'
  | 'SCOPE_NOT_FOUND'
  | 'GENERATION_ERROR'
  | 'QUERY_ERROR'
  | 'SEND_ERROR'
  | 'MAIL_EXPIRED'
/** 计划自动停用原因（spec 9.3）；人工停用与启用中为 null */
export type DisabledReason = 'OWNER_DISABLED' | 'OWNER_NO_ACCESS' | 'SCOPE_NOT_FOUND' | 'NO_OWNER' | 'INVALID_RULE'

/** 类型参数：告警汇总 {severities?}（空 = 全部）、设备状态 {}、遥测 {productKey, deviceKeys 1～20, properties 1～8} */
export interface ReportParams {
  severities?: AlarmSeverity[]
  productKey?: string
  deviceKeys?: string[]
  properties?: string[]
}

/** 用户引用（收件人） */
export interface ReportUserRef {
  username: string
  displayName: string | null
}

/** 计划最近一次运行 */
export interface LastRun {
  id: number
  state: RunState
  reason: RunReason | null
  periodLabel: string
  createdAt: string
}

/** 计划视图；permissions.manage 可写（含启停、立即运行），download 可下载运行文件 */
export interface ReportSchedule {
  id: number
  name: string
  description: string | null
  type: ReportType
  params: ReportParams
  scope: DashboardScopeView
  frequency: ReportFrequency
  /** 周报 1～7（1 = 周一），其他频率为 null */
  weekday: number | null
  /** HH:mm */
  sendTime: string
  timezone: string
  recipients: ReportUserRef[]
  extraEmails: string[]
  enabled: boolean
  disabledReason: DisabledReason | null
  /** 下次定时运行；停用时为 null */
  nextRunAt: string | null
  /** 负责人（执行身份）；演示种子可能没有 */
  ownerName: string | null
  lastRun: LastRun | null
  version: number
  createdByName: string | null
  updatedByName: string | null
  createdAt: string
  updatedAt: string
  permissions: { manage: boolean; download: boolean }
}

/** 运行视图（不含文件内容）；canDownload = 有可下载的文件且调用者有下载权限 */
export interface ReportRun {
  id: number
  trigger: 'SCHEDULED' | 'MANUAL'
  triggeredByName: string | null
  periodStart: string
  periodEnd: string
  periodLabel: string
  state: RunState
  reason: RunReason | null
  attempts: number
  lastError: string | null
  rowCount: number | null
  sizeBytes: number | null
  recipientCount: number | null
  createdAt: string
  generatedAt: string | null
  sentAt: string | null
  canDownload: boolean
}

/** 运行记录分页；channelConfigured 为邮件通道是否已配置（未配置时运行停在「待发送」） */
export interface RunPage extends PageView<ReportRun> {
  channelConfigured: boolean
}

/** 收件人候选：hasEmail 为假时收不到邮件 */
export interface RecipientCandidate {
  username: string
  displayName: string | null
  hasEmail: boolean
}

/** 列表查询：keyword 按名称字面匹配；page 从 1 开始 */
export interface ReportScheduleQuery {
  keyword?: string
  type?: ReportType | ''
  enabled?: boolean
  page?: number
  size?: number
}

/** 创建请求；enabled 缺省 true */
export interface ReportScheduleInput {
  name: string
  description?: string | null
  type: ReportType
  params: ReportParams
  scope: DashboardScopeInput
  frequency: ReportFrequency
  weekday: number | null
  sendTime: string
  timezone: string
  recipients: string[]
  extraEmails: string[]
  enabled?: boolean
}

/** 修改请求（整体替换）：expectedVersion 为打开编辑时的版本；type 不可改；description 省略即清除；enabled 省略保持原状 */
export interface UpdateReportScheduleInput extends ReportScheduleInput {
  expectedVersion: number
}

/** 收件人候选查询：范围缺省为全租户 */
export interface RecipientQuery {
  type: ReportType
  scopeType?: 'TENANT' | 'PROJECT' | 'SITE'
  scopeCode?: string
  keyword?: string
}

const base = '/api/v1/report-schedules'

/** 去掉空串、undefined 与 null 的参数 */
function clean(params: object): Record<string, unknown> {
  return Object.fromEntries(Object.entries(params).filter(([, v]) => v !== undefined && v !== null && v !== ''))
}

/** 分页列出可见的计划（更新时间倒序） */
export function listReportSchedules(q: ReportScheduleQuery = {}): Promise<PageView<ReportSchedule>> {
  return http.get<PageView<ReportSchedule>>(base, { params: clean(q) }).then((r) => r.data)
}

/** 计划详情；不存在或不可见 404 */
export function getReportSchedule(id: number): Promise<ReportSchedule> {
  return http.get<ReportSchedule>(`${base}/${id}`).then((r) => r.data)
}

/** 创建；负责人为操作人 */
export function createReportSchedule(body: ReportScheduleInput): Promise<ReportSchedule> {
  return http.post<ReportSchedule>(base, body).then((r) => r.data)
}

/** 整体修改；成功后 version + 1，负责人改为操作人 */
export function updateReportSchedule(id: number, body: UpdateReportScheduleInput): Promise<ReportSchedule> {
  return http.put<ReportSchedule>(`${base}/${id}`, body).then((r) => r.data)
}

/** 删除（运行记录与文件一并删除） */
export function deleteReportSchedule(id: number): Promise<void> {
  return http.delete(`${base}/${id}`).then(() => undefined)
}

/** 启用：负责人改为操作人并清除停用原因 */
export function enableReportSchedule(id: number): Promise<ReportSchedule> {
  return http.post<ReportSchedule>(`${base}/${id}/enable`).then((r) => r.data)
}

/** 停用 */
export function disableReportSchedule(id: number): Promise<ReportSchedule> {
  return http.post<ReportSchedule>(`${base}/${id}/disable`).then((r) => r.data)
}

/** 立即运行最近一个完整周期（202，返回运行视图）；会发邮件给全部收件人 */
export function runReportNow(id: number): Promise<ReportRun> {
  return http.post<ReportRun>(`${base}/${id}/run`).then((r) => r.data)
}

/** 运行记录分页（创建时刻倒序） */
export function listReportRuns(id: number, page: number, size: number): Promise<RunPage> {
  return http.get<RunPage>(`${base}/${id}/runs`, { params: { page, size } }).then((r) => r.data)
}

/** 收件人候选：在该范围上持有该类型数据权限的本租户启用用户（最多 50 个） */
export function reportRecipientCandidates(params: RecipientQuery): Promise<RecipientCandidate[]> {
  return http.get<RecipientCandidate[]>(`${base}/recipients`, { params: clean(params) }).then((r) => r.data)
}

/** 下载运行的 CSV 文件（Blob，文件名「<名称>-<周期标签>.csv」）；没有文件 409 REPORT_FILE_UNAVAILABLE */
export function downloadReportRun(id: number): Promise<ExportFile> {
  return fetchFile(`/api/v1/report-runs/${id}/file`, {}, t('report.fileFallback', { id }))
}
