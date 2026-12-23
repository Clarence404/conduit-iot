/**
 * 批量任务的显示文案与纯函数（V0.4-A3 spec 8）：任务 / 设备状态标签、暂停原因说明、设备原因码与接口错误码的说明（按当前语言）、
 * 灰度比例换算台数、失败率、进度分段、任务内容与范围的摘要。界面只用这里的结果，不在组件里散落文案。
 */
import type {
  BatchCounts,
  BatchItemState,
  BatchJobState,
  BatchJobType,
  BatchJobView,
  BatchPauseReason,
  BatchThresholdSample,
  ServiceView,
} from '@/api/types'
import { t } from '@/i18n'
import { lazyLabels } from '@/i18n/lazyLabels'
import type { TagType } from './commandStatus'

/** 任务类型的名称（读取时按当前语言） */
export const JOB_TYPE_LABELS: Record<BatchJobType, string> = lazyLabels(
  ['SET_DESIRED', 'INVOKE_SERVICE', 'ROTATE_SECRET', 'UPGRADE_FIRMWARE'],
  'batch.type',
)

/** 任务状态的标签颜色（CREATED 只是数据库瞬态，按运行中显示） */
const JOB_STATE_TAG: Record<BatchJobState, TagType> = {
  CREATED: 'primary',
  RUNNING: 'primary',
  PAUSED: 'warning',
  COMPLETED: 'success',
  CANCELLED: 'info',
  EXPIRED: 'info',
}

/** 任务状态下拉的选项（不含瞬态 CREATED）；label 读取时按当前语言 */
export const JOB_STATE_OPTIONS: { value: BatchJobState; label: string }[] = (
  ['RUNNING', 'PAUSED', 'COMPLETED', 'CANCELLED', 'EXPIRED'] as BatchJobState[]
).map((value) => ({
  value,
  get label() {
    return t(`batch.state.${value}`)
  },
}))

/** 暂停原因的短文案，用于列表标签「已暂停（灰度）」 */
const PAUSE_SHORT: Record<BatchPauseReason, string> = lazyLabels(
  ['MANUAL', 'CANARY', 'THRESHOLD', 'PERMISSION', 'PACKAGE_DELETED'],
  'batch.pauseShort',
)

/** 任务是否已进入终态（不再轮询、不可操作） */
export function isJobFinal(state: BatchJobState): boolean {
  return state === 'COMPLETED' || state === 'CANCELLED' || state === 'EXPIRED'
}

/** 任务状态标签；暂停时带原因，如「已暂停（灰度）」 */
export function jobStateMeta(state: BatchJobState, pauseReason: BatchPauseReason | null): { label: string; tagType: TagType } {
  const tagType = JOB_STATE_TAG[state]
  if (!tagType) return { label: state, tagType: 'info' }
  const label = t(`batch.state.${state}`)
  if (state === 'PAUSED' && pauseReason) {
    return { label: t('batch.stateWithReason', { state: label, reason: PAUSE_SHORT[pauseReason] ?? pauseReason }), tagType }
  }
  return { label, tagType }
}

/** 设备状态的标签颜色 */
const ITEM_STATE_TAG: Record<BatchItemState, TagType> = {
  PENDING: 'info',
  RUNNING: 'primary',
  SUCCEEDED: 'success',
  FAILED: 'danger',
  SKIPPED: 'info',
  UNKNOWN: 'warning',
}

/** 设备状态下拉的选项；label 读取时按当前语言 */
export const ITEM_STATE_OPTIONS: { value: BatchItemState; label: string }[] = (
  Object.keys(ITEM_STATE_TAG) as BatchItemState[]
).map((value) => ({
  value,
  get label() {
    return t(`batch.itemState.${value}`)
  },
}))

/** 设备状态的标签与颜色；未知状态原样显示 */
export function itemStateMeta(state: BatchItemState): { label: string; tagType: TagType } {
  const tagType = ITEM_STATE_TAG[state]
  return tagType ? { label: t(`batch.itemState.${state}`), tagType } : { label: state, tagType: 'info' }
}

/** 设备原因码的说明（本任务新增的原因 + A1 / A2 沿用的原因）；未知代码原样返回。原因码本身不变，渲染时翻译 */
const ITEM_REASONS: Record<string, string> = lazyLabels(
  [
    'CANCELLED',
    'DEADLINE',
    'OFFLINE_UNTIL_DEADLINE',
    'DEVICE_DELETED',
    'DEVICE_DISABLED',
    'PERMISSION_REVOKED',
    'PROPERTY_NOT_WRITABLE',
    'SERVICE_NOT_FOUND',
    'INVALID_PARAMS',
    'INVALID_VALUE',
    'DEVICE_FAILED',
    'REJECTED',
    'NO_RESULT',
    'NOT_ACKED',
    'DEVICE_OFFLINE',
    'TOO_MANY_PENDING',
    'NO_SUBSCRIBER',
    'EXPIRED_BEFORE_SEND',
    'NO_DISPATCH_REPORT',
    'TAKEOVER_UNKNOWN',
    'SHADOW_TOO_LARGE',
    'TOO_MANY_PROPERTIES',
    // V0.4-B 批量轮换密钥与退役
    'DEVICE_RETIRED',
    'DISPATCH_FAILED',
    'EXPIRED',
    'NO_ACK',
    // V0.4-C 批量升级固件（NO_ACK 等含义与轮换不同的原因见 UPGRADE_REASONS）
    'ALREADY_AT_VERSION',
    'OTA_NOT_CONFIGURED',
    'PACKAGE_DELETED',
    // V0.4-D 经网关的子设备不支持轮换密钥与升级固件
    'SUB_DEVICE_VIA_GATEWAY',
  ],
  'batch.reason',
)

/**
 * 批量轮换密钥（ROTATE_SECRET）的原因：结果取自轮换记录。CANCELLED / SUPERSEDED 与重置、退役、停用来自轮换被结束的原因，
 * 说明（detail）里是轮换状态或轮换原因码（服务端 BatchResultTracker.mapRotation）。
 */
const ROTATE_REASONS: Record<string, string> = lazyLabels(
  ['REJECTED', 'CANCELLED', 'SUPERSEDED', 'RESET', 'RETIRED', 'DISABLED'],
  'batch.rotateReason',
)

/** 轮换状态码：作为说明出现时已由原因表达，不再重复显示 */
const ROTATION_STATE_CODES = new Set(['CANCELLED', 'SUPERSEDED'])
/** 轮换原因码作为说明时的文案 */
const ROTATION_DETAIL: Record<string, string> = lazyLabels(['NO_RECONNECT', 'NO_ACK', 'DISPATCH_FAILED'], 'batch.rotationDetail')

/**
 * 批量升级固件（UPGRADE_FIRMWARE）的原因：结果取自升级记录（服务端 BatchResultTracker.mapUpgrade）。
 * NO_ACK 是最终结果、不被之后的成功改写，说明里写明去设备固件记录看后续结果；TIMED_OUT 的说明是升级原因码（NO_RESULT），
 * 被取消的升级原因为升级的结束原因、说明为升级状态 CANCELLED。
 */
const UPGRADE_REASONS: Record<string, string> = lazyLabels(
  ['DEVICE_FAILED', 'NO_ACK', 'TIMED_OUT', 'CANCELLED', 'SUPERSEDED', 'RETIRED', 'DISABLED'],
  'batch.upgradeReason',
)
/** 升级原因码作为说明时的文案；升级状态码 CANCELLED 作为说明时不重复显示 */
const UPGRADE_DETAIL: Record<string, string> = lazyLabels(['NO_RESULT'], 'batch.upgradeDetail')

/** 原因与说明拼成「原因（说明）」（标点随语言） */
function withDetail(text: string, detail: string): string {
  return t('batch.withDetail', { text, detail })
}

/**
 * 设备原因的显示文本；有设备回传的说明时附在后面；两者都没有为「—」。
 * @param type 任务类型：ROTATE_SECRET / UPGRADE_FIRMWARE 的部分原因码含义不同（如 REJECTED 是设备拒绝新密钥、NO_ACK 是设备未响应升级），
 *             说明里的轮换 / 升级状态与原因码也译成当前语言
 */
export function itemReasonText(reason: string | null, detail?: string | null, type?: BatchJobType): string {
  if (type === 'UPGRADE_FIRMWARE') {
    if (!reason) return detail ?? '—'
    const text = UPGRADE_REASONS[reason] ?? ITEM_REASONS[reason] ?? reason
    if (!detail || detail === 'CANCELLED') return text
    return withDetail(text, UPGRADE_DETAIL[detail] ?? detail)
  }
  if (type === 'ROTATE_SECRET') {
    if (!reason) return detail ?? '—'
    const text = ROTATE_REASONS[reason] ?? ITEM_REASONS[reason] ?? reason
    if (!detail || ROTATION_STATE_CODES.has(detail)) return text
    return withDetail(text, ROTATION_DETAIL[detail] ?? detail)
  }
  if (!reason) return detail ?? '—'
  const text = ITEM_REASONS[reason] ?? reason
  return detail ? withDetail(text, detail) : text
}

/** 接口错误码在本模块里的专属说明；没有映射时调用方退回服务端的 detail */
const ERROR_MESSAGES: Record<string, string> = lazyLabels(
  [
    'NO_TARGET_DEVICES',
    'TOO_MANY_TARGETS',
    'TOO_MANY_ACTIVE_JOBS',
    'JOB_STATE_CONFLICT',
    'SERVICE_NOT_FOUND',
    'PROPERTY_NOT_WRITABLE',
    'SHADOW_TOO_LARGE',
    'TOO_MANY_PROPERTIES',
    'INVALID_PAYLOAD',
    'PACKAGE_NOT_FOUND',
    'OTA_NOT_CONFIGURED',
    'PACKAGE_DELETED',
  ],
  'batch.error',
)

/** 把接口错误码转为说明；未映射的码返回 null */
export function batchErrorText(code: string | null): string | null {
  return code ? (ERROR_MESSAGES[code] ?? null) : null
}

/**
 * 灰度比例换算为台数：向上取整，至少 1 台，不超过总台数；总台数为 0 或比例非正时为 0（不灰度）。
 */
export function canarySizeFor(total: number, percent: number): number {
  if (!(total > 0) || !(percent > 0)) return 0
  return Math.min(total, Math.max(1, Math.ceil((total * Math.min(percent, 100)) / 100)))
}

/** 已结束台数（成功 + 失败 + 结果未知）；跳过的设备不计入失败率分母 */
export function finishedCount(c: BatchCounts): number {
  return c.succeeded + c.failed + c.unknown
}

/** 失败率（失败 / 已结束，0～100，保留 1 位）；没有已结束设备时为 null */
export function failureRate(c: BatchCounts): number | null {
  const done = finishedCount(c)
  return done > 0 ? Math.round((c.failed / done) * 1000) / 10 : null
}

/** 阈值判断样本的失败率（失败 / 结束，保留 1 位）；样本为空时为 null */
export function sampleRate(s: BatchThresholdSample): number | null {
  return s.finished > 0 ? Math.round((s.failed / s.finished) * 1000) / 10 : null
}

/** 进度条的一段 */
export interface ProgressSegment {
  key: 'succeeded' | 'failed' | 'unknown' | 'skipped'
  label: string
  count: number
  /** 占总数的百分比（0～100） */
  percent: number
}

/** 进度条分段：成功 / 失败 / 未知 / 跳过，按占总数的比例；总数为 0 时全部为 0 */
export function progressSegments(c: BatchCounts): ProgressSegment[] {
  const parts: [ProgressSegment['key'], string, number][] = [
    ['succeeded', t('batch.itemState.SUCCEEDED'), c.succeeded],
    ['failed', t('batch.itemState.FAILED'), c.failed],
    ['unknown', t('batch.itemState.UNKNOWN'), c.unknown],
    ['skipped', t('batch.itemState.SKIPPED'), c.skipped],
  ]
  return parts.map(([key, label, count]) => ({ key, label, count, percent: c.total > 0 ? (count / c.total) * 100 : 0 }))
}

/**
 * 灰度暂停的说明：首批 N 台已完成：成功 x、失败 y，确认后继续剩余 M 台。
 * 首批中「等上线」的设备处于执行中，既不在已完成里也不在剩余（待执行）里，只在 waitingOnline > 0 时另行注明。
 */
export function canaryPauseText(job: Pick<BatchJobView, 'canarySize' | 'counts' | 'waitingOnline'>): string {
  const c = job.counts
  let text = t('batch.pause.canary', { size: job.canarySize, succeeded: c.succeeded, failed: c.failed, pending: c.pending })
  if (job.waitingOnline > 0) text += t('batch.pause.canaryWaiting', { n: job.waitingOnline })
  return text
}

/**
 * 阈值暂停的说明：用服务端判断暂停所用的样本（上次继续之后结束的设备）算失败率，并写明样本台数，
 * 避免与累计失败率混淆。
 */
export function thresholdPauseText(job: Pick<BatchJobView, 'failureThreshold' | 'thresholdSample'>): string {
  const s = job.thresholdSample
  const rate = sampleRate(s)
  return t('batch.pause.threshold', { rate: rate ?? '—', finished: s.finished, failed: s.failed, threshold: job.failureThreshold })
}

/** 暂停原因的完整说明；非暂停状态为空串 */
export function pauseExplain(job: BatchJobView): string {
  if (job.state !== 'PAUSED' || !job.pauseReason) return ''
  switch (job.pauseReason) {
    case 'CANARY':
      return canaryPauseText(job)
    case 'THRESHOLD':
      return thresholdPauseText(job)
    case 'PERMISSION':
      return t('batch.pause.permission')
    case 'PACKAGE_DELETED':
      return t('batch.pause.packageDeleted')
    default:
      return t('batch.pause.manual')
  }
}

/**
 * 是否显示「继续」：只有已暂停的任务；因固件包已删除而暂停的不能继续（服务端返回 409 PACKAGE_DELETED），隐藏按钮，
 * 由暂停说明提示取消后重建。
 */
export function canResume(job: Pick<BatchJobView, 'state' | 'pauseReason'>): boolean {
  return job.state === 'PAUSED' && job.pauseReason !== 'PACKAGE_DELETED'
}

/**
 * 任务内容摘要：设期望值「属性 = 值」，调用服务「服务（参数）」，轮换密钥为固定说明（载荷为空），
 * 升级固件「升级到 目标版本（单台有效期 N 分钟）」，固件包已删除（targetVersion 为 null）时为「固件包已删除」
 */
export function payloadSummary(job: Pick<BatchJobView, 'type' | 'payload' | 'targetVersion'>): string {
  const p = job.payload ?? {}
  const separator = t('batch.summary.separator')
  if (job.type === 'ROTATE_SECRET') return t('batch.summary.rotate')
  if (job.type === 'UPGRADE_FIRMWARE') {
    if (!job.targetVersion) return t('batch.summary.packageDeleted')
    return t('batch.summary.upgrade', { version: job.targetVersion, minutes: p.timeoutMinutes ?? 60 })
  }
  if (job.type === 'SET_DESIRED') {
    const entries = Object.entries(p.desired ?? {})
    return entries.length ? entries.map(([k, v]) => `${k} = ${String(v)}`).join(separator) : '—'
  }
  const params = Object.entries(p.params ?? {})
  const service = p.service ?? '—'
  if (!params.length) return service
  return t('batch.summary.service', { service, params: params.map(([k, v]) => `${k} = ${String(v)}`).join(separator) })
}

/** 圈选范围的说明：全部设备 / 项目 / 站点 / 资产 / 来自某任务 */
export function targetSummary(target: Record<string, unknown> | null): string {
  if (!target) return '—'
  const str = (k: string) => (typeof target[k] === 'string' ? (target[k] as string) : '')
  switch (target.type) {
    case 'PROJECT':
      return t('batch.target.project', { name: str('projectName') || str('projectCode') })
    case 'SITE':
      return t('batch.target.site', { name: str('siteName') || str('siteCode') })
    case 'ASSET':
      return t('batch.target.asset', { name: str('assetName') || str('assetCode') })
    case 'JOB':
      return t('batch.target.job', { name: str('fromJobName') || String(target.fromJobId ?? '') })
    default:
      return t('batch.target.allDevices')
  }
}

/** 默认任务名称：「设期望值：powerLimit = 80（华东站，128 台）」，超过 64 字符时截断 */
export function defaultJobName(type: BatchJobType, content: string, scope: string, count: number): string {
  const name = t('batch.defaultName', { type: JOB_TYPE_LABELS[type], content, scope, count })
  return name.length > 64 ? `${name.slice(0, 63)}…` : name
}

/** 设备明细里 refId 列的标题：影子版本 / 指令 id / 轮换 id / 升级 id（按类型分派，新增类型须在此登记） */
export function refColumnLabel(type: BatchJobType): string {
  return t(`batch.ref.${type}`)
}

/** 设备链到详情的哪个标签：设期望值看影子，调用服务看控制，轮换密钥看凭据，升级固件看固件 */
export function deviceTabForJob(type: BatchJobType): 'shadow' | 'control' | 'credential' | 'firmware' {
  switch (type) {
    case 'SET_DESIRED':
      return 'shadow'
    case 'INVOKE_SERVICE':
      return 'control'
    case 'ROTATE_SECRET':
      return 'credential'
    case 'UPGRADE_FIRMWARE':
      return 'firmware'
  }
}

/** 服务的显示名称：名称（标识） */
export function serviceLabel(s: Pick<ServiceView, 'name' | 'identifier'>): string {
  return t('common.named', { name: s.name, identifier: s.identifier })
}
