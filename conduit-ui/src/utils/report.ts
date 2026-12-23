/**
 * 报表计划的显示与判断工具（V0.6-C spec 4、9.3、11）：类型 / 级别 / 星期的名称、频率文案（如「每周一 08:00 · Asia/Shanghai」）、
 * 范围文案、运行状态与原因、计划停用原因、有文件 / 未结束的运行判断、计划可选的 IANA 时区列表，以及错误码提示与版本冲突读取；
 * 文字均在调用时按当前语言取词条。
 */
import { problemBody, problemCode, problemMessage } from '@/api/errors'
import { t } from '@/i18n'
import { lazyLabels } from '@/i18n/lazyLabels'
import type { AlarmSeverity } from '@/api/alarms'
import type { DashboardScopeView } from '@/api/dashboards'
import type { ReportFrequency, ReportSchedule, ReportType, RunReason, RunState } from '@/api/reports'

/** 按当前语言取 label 的下拉选项 */
function lazyOptions<V extends string>(values: readonly V[], prefix: string): { value: V; label: string }[] {
  return values.map((value) => ({
    value,
    get label() {
      return t(`${prefix}.${value}`)
    },
  }))
}

/** 报表类型名称，顺序即界面顺序 */
export const REPORT_TYPE_LABELS: Record<ReportType, string> = lazyLabels(['ALARM_SUMMARY', 'DEVICE_STATUS', 'TELEMETRY'], 'report.type')

/** 告警级别选项（告警汇总参数） */
export const SEVERITY_OPTIONS: { value: AlarmSeverity; label: string }[] = lazyOptions(['CRITICAL', 'MAJOR', 'MINOR'], 'alarm.severity')

/** 频率选项 */
export const FREQUENCY_OPTIONS: { value: ReportFrequency; label: string }[] = lazyOptions(['DAILY', 'WEEKLY', 'MONTHLY'], 'report.frequency')

/** ISO 星期（1 = 周一）的名称，不含「周」字；下标 0 与越界为空串 */
export function weekdayLabel(weekday: number): string {
  return weekday >= 1 && weekday <= 7 ? t(`report.weekday.${weekday}`) : ''
}

/** 计划的缺省时区 */
export const DEFAULT_TIMEZONE = 'Asia/Shanghai'

/** 遥测设备、测点，用户收件人、另填邮箱的个数上限（与服务端一致） */
export const REPORT_LIMITS = { devices: 20, properties: 8, recipients: 20, emails: 10 } as const

/**
 * 频率文案：日报「每天 08:00 · 时区」、周报「每周一 08:00 · 时区」、月报「每月 1 日 08:00 · 时区」。
 */
export function frequencyText(s: Pick<ReportSchedule, 'frequency' | 'weekday' | 'sendTime' | 'timezone'>): string {
  let day: string
  switch (s.frequency) {
    case 'DAILY':
      day = t('report.every.daily')
      break
    case 'WEEKLY':
      day = t('report.every.weekly', { day: weekdayLabel(s.weekday ?? 0) })
      break
    case 'MONTHLY':
      day = t('report.every.monthly')
      break
  }
  return `${day} ${s.sendTime} · ${s.timezone}`
}

/** 范围文案：全租户 / 项目：名称 / 站点：名称（名称缺失时用编码） */
export function scopeText(s: DashboardScopeView): string {
  if (s.type === 'TENANT') return t('org.tenantWide')
  return t(s.type === 'PROJECT' ? 'report.scope.project' : 'report.scope.site', { name: s.name ?? s.code ?? '' })
}

const RUN_STATE_TYPES: Record<RunState, 'primary' | 'success' | 'warning' | 'danger' | 'info'> = {
  PENDING: 'info',
  GENERATING: 'primary',
  READY: 'warning',
  SENT: 'success',
  FAILED: 'danger',
  SKIPPED: 'info',
}

/** 运行状态中文 */
export function runStateText(state: RunState): string {
  return RUN_STATE_TYPES[state] ? t(`report.runState.${state}`) : state
}

/** 运行状态标签颜色（el-tag type） */
export function runStateType(state: RunState): 'primary' | 'success' | 'warning' | 'danger' | 'info' {
  return RUN_STATE_TYPES[state] ?? 'info'
}

const RUN_REASON_LABELS: Record<RunReason, string> = lazyLabels(
  [
    'NO_RECIPIENTS',
    'TOO_LARGE',
    'OWNER_DISABLED',
    'OWNER_NO_ACCESS',
    'TENANT_DISABLED',
    'SCOPE_NOT_FOUND',
    'GENERATION_ERROR',
    'QUERY_ERROR',
    'SEND_ERROR',
    'MAIL_EXPIRED',
  ],
  'report.runReason',
)

/** 运行原因中文；没有为空串，未知原因原样显示 */
export function runReasonText(reason: string | null | undefined): string {
  if (!reason) return ''
  return RUN_REASON_LABELS[reason as RunReason] ?? reason
}

const DISABLED_REASON_LABELS: Record<string, string> = lazyLabels(
  ['NO_OWNER', 'OWNER_DISABLED', 'OWNER_NO_ACCESS', 'SCOPE_NOT_FOUND', 'INVALID_RULE'],
  'report.disabledReason',
)

/** 计划自动停用原因中文；没有为空串，未知原因原样显示 */
export function disabledReasonText(reason: string | null | undefined): string {
  if (!reason) return ''
  return DISABLED_REASON_LABELS[reason] ?? reason
}

/**
 * 运行是否未结束（详情页据此每 5 秒刷新）：等待生成、生成中；待发送只在邮件通道已配置时算（未配置时会一直停在待发送）。
 */
export function runUnfinished(r: { state: RunState }, channelConfigured: boolean): boolean {
  return r.state === 'PENDING' || r.state === 'GENERATING' || (r.state === 'READY' && channelConfigured)
}

/** 不支持 Intl.supportedValuesOf 的浏览器的退路 */
const FALLBACK_ZONES = ['Asia/Shanghai', 'Asia/Hong_Kong', 'Asia/Tokyo', 'Asia/Singapore', 'Europe/London', 'Europe/Berlin', 'America/New_York', 'UTC']

/**
 * 计划可选的时区（IANA 地区名）：浏览器支持的全部时区去掉 Etc/* 与 GMT（服务端拒绝，Etc/GMT-8 的符号与直觉相反），补上 UTC，去重。
 */
export function reportTimeZones(): string[] {
  let all: string[]
  try {
    all = typeof Intl.supportedValuesOf === 'function' ? Intl.supportedValuesOf('timeZone') : FALLBACK_ZONES
  } catch {
    all = FALLBACK_ZONES
  }
  const zones = all.filter((z) => !z.startsWith('Etc/') && z !== 'GMT')
  for (const z of [DEFAULT_TIMEZONE, 'UTC']) {
    if (!zones.includes(z)) zones.push(z)
  }
  return [...new Set(zones)]
}

const ERROR_LABELS: Record<string, string> = lazyLabels(
  [
    'TOO_MANY_SCHEDULES',
    'REPORT_RUN_IN_PROGRESS',
    'REPORT_OWNER_MISSING',
    'REPORT_SCHEDULE_DISABLED',
    'INVALID_TIMEZONE',
    'REPORT_NAME_EXISTS',
    'SCOPE_NOT_FOUND',
    'REPORT_FILE_UNAVAILABLE',
  ],
  'report.error',
)

/** 报表接口错误的提示：按错误码给出本模块说明，其余用服务端 detail（INVALID_REPORT_PARAMS、SCOPE_IN_USE 等已按语言本地化） */
export function reportErrorMessage(error: unknown): string {
  const code = problemCode(error)
  return (code && Object.hasOwn(ERROR_LABELS, code) ? ERROR_LABELS[code] : null) ?? problemMessage(error)
}

/** 409 REPORT_VERSION_CONFLICT 的当前版本与更新人；其他错误返回 null */
export function reportVersionConflict(error: unknown): { version: number | null; updatedByName: string | null } | null {
  if (problemCode(error) !== 'REPORT_VERSION_CONFLICT') return null
  const body = problemBody(error)
  return {
    version: typeof body?.version === 'number' ? body.version : null,
    updatedByName: typeof body?.updatedByName === 'string' ? body.updatedByName : null,
  }
}
