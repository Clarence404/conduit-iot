/**
 * 报表计划的显示与判断工具（V0.6-C spec 4、9.3、11）：类型 / 级别 / 星期的中文、频率文案（如「每周一 08:00 · Asia/Shanghai」）、
 * 范围文案、运行状态与原因中文、计划停用原因中文、有文件 / 未结束的运行判断、计划可选的 IANA 时区列表，以及错误码中文提示与版本冲突读取。
 */
import { problemBody, problemCode, problemMessage } from '@/api/errors'
import type { AlarmSeverity } from '@/api/alarms'
import type { DashboardScopeView } from '@/api/dashboards'
import type { ReportFrequency, ReportSchedule, ReportType, RunReason, RunState } from '@/api/reports'

/** 报表类型中文，顺序即界面顺序 */
export const REPORT_TYPE_LABELS: Record<ReportType, string> = {
  ALARM_SUMMARY: '告警汇总',
  DEVICE_STATUS: '设备状态',
  TELEMETRY: '遥测',
}

/** 告警级别选项（告警汇总参数） */
export const SEVERITY_OPTIONS: { value: AlarmSeverity; label: string }[] = [
  { value: 'CRITICAL', label: '紧急' },
  { value: 'MAJOR', label: '重要' },
  { value: 'MINOR', label: '次要' },
]

/** 频率选项 */
export const FREQUENCY_OPTIONS: { value: ReportFrequency; label: string }[] = [
  { value: 'DAILY', label: '日报' },
  { value: 'WEEKLY', label: '周报' },
  { value: 'MONTHLY', label: '月报' },
]

/** ISO 星期（1 = 周一）的中文 */
export const WEEKDAY_LABELS = ['', '一', '二', '三', '四', '五', '六', '日'] as const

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
      day = '每天'
      break
    case 'WEEKLY':
      day = `每周${WEEKDAY_LABELS[s.weekday ?? 0] ?? ''}`
      break
    case 'MONTHLY':
      day = '每月 1 日'
      break
  }
  return `${day} ${s.sendTime} · ${s.timezone}`
}

/** 范围文案：全租户 / 项目：名称 / 站点：名称（名称缺失时用编码） */
export function scopeText(s: DashboardScopeView): string {
  if (s.type === 'TENANT') return '全租户'
  return `${s.type === 'PROJECT' ? '项目' : '站点'}：${s.name ?? s.code ?? ''}`
}

const RUN_STATE_META: Record<RunState, { label: string; type: 'primary' | 'success' | 'warning' | 'danger' | 'info' }> = {
  PENDING: { label: '等待生成', type: 'info' },
  GENERATING: { label: '生成中', type: 'primary' },
  READY: { label: '待发送', type: 'warning' },
  SENT: { label: '已发送', type: 'success' },
  FAILED: { label: '失败', type: 'danger' },
  SKIPPED: { label: '已跳过', type: 'info' },
}

/** 运行状态中文 */
export function runStateText(state: RunState): string {
  return RUN_STATE_META[state]?.label ?? state
}

/** 运行状态标签颜色（el-tag type） */
export function runStateType(state: RunState): 'primary' | 'success' | 'warning' | 'danger' | 'info' {
  return RUN_STATE_META[state]?.type ?? 'info'
}

const RUN_REASON_LABELS: Record<RunReason, string> = {
  NO_RECIPIENTS: '没有收件人',
  TOO_LARGE: '数据超过上限，未生成文件',
  OWNER_DISABLED: '负责人已停用',
  OWNER_NO_ACCESS: '负责人已无权限',
  TENANT_DISABLED: '租户已停用',
  SCOPE_NOT_FOUND: '范围已不存在',
  GENERATION_ERROR: '生成失败',
  QUERY_ERROR: '查询被拒绝',
  SEND_ERROR: '发送失败',
  MAIL_EXPIRED: '超过发送时限，未发送',
}

/** 运行原因中文；没有为空串，未知原因原样显示 */
export function runReasonText(reason: string | null | undefined): string {
  if (!reason) return ''
  return RUN_REASON_LABELS[reason as RunReason] ?? reason
}

const DISABLED_REASON_LABELS: Record<string, string> = {
  NO_OWNER: '演示计划，启用后以启用者为负责人',
  OWNER_DISABLED: '负责人已停用',
  OWNER_NO_ACCESS: '负责人已无权限',
  SCOPE_NOT_FOUND: '范围已不存在',
  INVALID_RULE: '定时规则无效，请编辑后启用',
}

/** 计划自动停用原因中文；没有为空串，未知原因原样显示 */
export function disabledReasonText(reason: string | null | undefined): string {
  if (!reason) return ''
  return DISABLED_REASON_LABELS[reason] ?? reason
}

/** 运行是否有可下载的文件：待发送、已发送，或超过发送时限被跳过的（服务端 canDownload 已含同一判断，这里再兜一层） */
export function runHasFile(r: { state: RunState; reason: RunReason | null }): boolean {
  if (r.reason === 'TOO_LARGE') return false
  return r.state === 'READY' || r.state === 'SENT' || (r.state === 'SKIPPED' && r.reason === 'MAIL_EXPIRED')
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

/** 报表接口错误的中文提示：按错误码给出，其余用服务端 detail（INVALID_REPORT_PARAMS、SCOPE_IN_USE 等的 detail 已是中文） */
export function reportErrorMessage(error: unknown): string {
  switch (problemCode(error)) {
    case 'TOO_MANY_SCHEDULES':
      return '本租户最多 50 个报表计划，请先删除不用的计划'
    case 'REPORT_RUN_IN_PROGRESS':
      return '已有正在生成的手动运行，请稍后再试'
    case 'REPORT_OWNER_MISSING':
      return '计划还没有负责人，请先启用或编辑保存'
    case 'INVALID_TIMEZONE':
      return '时区无效，请从列表中选择'
    case 'REPORT_NAME_EXISTS':
      return '报表名称已存在'
    case 'SCOPE_NOT_FOUND':
      return '范围不存在或无权管理'
    case 'REPORT_FILE_UNAVAILABLE':
      return '该运行没有可下载的文件'
    default:
      return problemMessage(error)
  }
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
