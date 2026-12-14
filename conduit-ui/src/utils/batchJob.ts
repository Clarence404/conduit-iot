/**
 * 批量任务的显示文案与纯函数（V0.4-A3 spec 8）：任务 / 设备状态标签、暂停原因说明、设备原因码与接口错误码的中文、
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
import type { TagType } from './commandStatus'

/** 任务类型的中文 */
export const JOB_TYPE_LABELS: Record<BatchJobType, string> = {
  SET_DESIRED: '设期望值',
  INVOKE_SERVICE: '调用服务',
  ROTATE_SECRET: '轮换密钥',
  UPGRADE_FIRMWARE: '升级固件',
}

/** 任务状态的中文与标签颜色（CREATED 只是数据库瞬态，按运行中显示） */
const JOB_STATE: Record<BatchJobState, { label: string; tagType: TagType }> = {
  CREATED: { label: '运行中', tagType: 'primary' },
  RUNNING: { label: '运行中', tagType: 'primary' },
  PAUSED: { label: '已暂停', tagType: 'warning' },
  COMPLETED: { label: '已完成', tagType: 'success' },
  CANCELLED: { label: '已取消', tagType: 'info' },
  EXPIRED: { label: '已到期', tagType: 'info' },
}

/** 任务状态下拉的选项（不含瞬态 CREATED） */
export const JOB_STATE_OPTIONS: { value: BatchJobState; label: string }[] = (
  ['RUNNING', 'PAUSED', 'COMPLETED', 'CANCELLED', 'EXPIRED'] as BatchJobState[]
).map((value) => ({ value, label: JOB_STATE[value].label }))

/** 暂停原因的短文案，用于列表标签「已暂停（灰度）」 */
const PAUSE_SHORT: Record<BatchPauseReason, string> = {
  MANUAL: '手动',
  CANARY: '灰度',
  THRESHOLD: '失败率超阈值',
  PERMISSION: '执行身份无权限',
  PACKAGE_DELETED: '固件包已删除',
}

/** 任务是否已进入终态（不再轮询、不可操作） */
export function isJobFinal(state: BatchJobState): boolean {
  return state === 'COMPLETED' || state === 'CANCELLED' || state === 'EXPIRED'
}

/** 任务状态标签；暂停时带原因，如「已暂停（灰度）」 */
export function jobStateMeta(state: BatchJobState, pauseReason: BatchPauseReason | null): { label: string; tagType: TagType } {
  const meta = JOB_STATE[state] ?? { label: state, tagType: 'info' as TagType }
  if (state === 'PAUSED' && pauseReason) {
    return { ...meta, label: `${meta.label}（${PAUSE_SHORT[pauseReason] ?? pauseReason}）` }
  }
  return { ...meta }
}

/** 设备状态的中文与标签颜色 */
const ITEM_STATE: Record<BatchItemState, { label: string; tagType: TagType }> = {
  PENDING: { label: '待执行', tagType: 'info' },
  RUNNING: { label: '执行中', tagType: 'primary' },
  SUCCEEDED: { label: '成功', tagType: 'success' },
  FAILED: { label: '失败', tagType: 'danger' },
  SKIPPED: { label: '跳过', tagType: 'info' },
  UNKNOWN: { label: '结果未知', tagType: 'warning' },
}

/** 设备状态下拉的选项 */
export const ITEM_STATE_OPTIONS: { value: BatchItemState; label: string }[] = (
  Object.keys(ITEM_STATE) as BatchItemState[]
).map((value) => ({ value, label: ITEM_STATE[value].label }))

/** 设备状态的标签与颜色；未知状态原样显示 */
export function itemStateMeta(state: BatchItemState): { label: string; tagType: TagType } {
  return ITEM_STATE[state] ?? { label: state, tagType: 'info' }
}

/** 设备原因码的中文（本任务新增的原因 + A1 / A2 沿用的原因）；未知代码原样返回 */
const ITEM_REASONS: Record<string, string> = {
  CANCELLED: '任务已取消，未执行',
  DEADLINE: '到截止时间仍未开始',
  OFFLINE_UNTIL_DEADLINE: '截止前设备一直离线',
  DEVICE_DELETED: '设备已删除',
  DEVICE_DISABLED: '设备已停用',
  PERMISSION_REVOKED: '执行身份已无该设备的下发权限',
  PROPERTY_NOT_WRITABLE: '属性不存在或已改为只读',
  SERVICE_NOT_FOUND: '服务已从物模型删除',
  INVALID_PARAMS: '参数不合格',
  INVALID_VALUE: '值不合格',
  DEVICE_FAILED: '设备返回失败',
  REJECTED: '设备拒绝了期望值',
  NO_RESULT: '截止时仍未收到结果',
  NOT_ACKED: '截止时设备仍未确认',
  DEVICE_OFFLINE: '设备离线，稍后重试',
  TOO_MANY_PENDING: '设备未结束的指令已满，稍后重试',
  NO_SUBSCRIBER: '设备未订阅指令',
  EXPIRED_BEFORE_SEND: '发送前已过期',
  NO_DISPATCH_REPORT: '未收到发送报告',
  TAKEOVER_UNKNOWN: '接手后无法确认',
  SHADOW_TOO_LARGE: '影子文档过大',
  TOO_MANY_PROPERTIES: '一次设置的属性过多',
  // V0.4-B 批量轮换密钥与退役
  DEVICE_RETIRED: '设备已退役',
  DISPATCH_FAILED: '下发失败',
  EXPIRED: '过期未完成',
  NO_ACK: '设备未确认新密钥',
  // V0.4-C 批量升级固件（NO_ACK 等含义与轮换不同的原因见 UPGRADE_REASONS）
  ALREADY_AT_VERSION: '已是目标版本',
  OTA_NOT_CONFIGURED: '未配置固件下载地址',
  PACKAGE_DELETED: '固件包已删除',
  // V0.4-D 经网关的子设备不支持轮换密钥与升级固件
  SUB_DEVICE_VIA_GATEWAY: '子设备经网关接入，不支持此操作',
}

/**
 * 批量轮换密钥（ROTATE_SECRET）的原因：结果取自轮换记录。CANCELLED / SUPERSEDED 与重置、退役、停用来自轮换被结束的原因，
 * 说明（detail）里是轮换状态或轮换原因码（服务端 BatchResultTracker.mapRotation）。
 */
const ROTATE_REASONS: Record<string, string> = {
  REJECTED: '设备拒绝',
  CANCELLED: '轮换已被取消',
  SUPERSEDED: '轮换已被新的轮换取代',
  RESET: '轮换因重置密钥取消',
  RETIRED: '轮换因设备退役取消',
  DISABLED: '轮换因设备停用取消',
}

/** 轮换状态码：作为说明出现时已由原因表达，不再重复显示 */
const ROTATION_STATE_CODES = new Set(['CANCELLED', 'SUPERSEDED'])
/** 轮换原因码作为说明时的中文 */
const ROTATION_DETAIL: Record<string, string> = {
  NO_RECONNECT: '设备未用新密钥重连',
  NO_ACK: '设备未确认新密钥',
  DISPATCH_FAILED: '下发失败',
}

/**
 * 批量升级固件（UPGRADE_FIRMWARE）的原因：结果取自升级记录（服务端 BatchResultTracker.mapUpgrade）。
 * NO_ACK 是最终结果、不被之后的成功改写，说明里写明去设备固件记录看后续结果；TIMED_OUT 的说明是升级原因码（NO_RESULT），
 * 被取消的升级原因为升级的结束原因、说明为升级状态 CANCELLED。
 */
const UPGRADE_REASONS: Record<string, string> = {
  DEVICE_FAILED: '设备报告失败',
  NO_ACK: '设备未响应升级（设备未在 2 分钟内响应，之后的结果见设备固件记录）',
  TIMED_OUT: '结果未知',
  CANCELLED: '升级已被取消',
  SUPERSEDED: '升级已被新的升级取代',
  RETIRED: '升级因设备退役取消',
  DISABLED: '升级因设备停用取消',
}
/** 升级原因码作为说明时的中文；升级状态码 CANCELLED 作为说明时不重复显示 */
const UPGRADE_DETAIL: Record<string, string> = {
  NO_RESULT: '有效期内没有结果',
}

/**
 * 设备原因的显示文本；有设备回传的说明时附在后面；两者都没有为「—」。
 * @param type 任务类型：ROTATE_SECRET / UPGRADE_FIRMWARE 的部分原因码含义不同（如 REJECTED 是设备拒绝新密钥、NO_ACK 是设备未响应升级），
 *             说明里的轮换 / 升级状态与原因码也译成中文
 */
export function itemReasonText(reason: string | null, detail?: string | null, type?: BatchJobType): string {
  if (type === 'UPGRADE_FIRMWARE') {
    if (!reason) return detail ?? '—'
    const text = UPGRADE_REASONS[reason] ?? ITEM_REASONS[reason] ?? reason
    if (!detail || detail === 'CANCELLED') return text
    return `${text}（${UPGRADE_DETAIL[detail] ?? detail}）`
  }
  if (type === 'ROTATE_SECRET') {
    if (!reason) return detail ?? '—'
    const text = ROTATE_REASONS[reason] ?? ITEM_REASONS[reason] ?? reason
    if (!detail || ROTATION_STATE_CODES.has(detail)) return text
    return `${text}（${ROTATION_DETAIL[detail] ?? detail}）`
  }
  if (!reason) return detail ?? '—'
  const text = ITEM_REASONS[reason] ?? reason
  return detail ? `${text}（${detail}）` : text
}

/** 接口错误码的中文；没有映射时调用方退回服务端的 detail */
const ERROR_MESSAGES: Record<string, string> = {
  NO_TARGET_DEVICES: '所选范围内没有可执行的启用设备',
  TOO_MANY_TARGETS: '目标设备数超过单个任务的上限，请缩小范围后分批执行',
  TOO_MANY_ACTIVE_JOBS: '进行中（含已暂停）的批量任务已达上限，请先完成或取消其他任务',
  JOB_STATE_CONFLICT: '任务状态已变化，请刷新后再操作',
  SERVICE_NOT_FOUND: '所选服务不存在或已被删除',
  PROPERTY_NOT_WRITABLE: '所选属性不存在或不是可写属性',
  SHADOW_TOO_LARGE: '期望值文档过大，请减少属性数量',
  TOO_MANY_PROPERTIES: '一次设置的属性过多，请减少属性数量',
  INVALID_PAYLOAD: '任务内容不合格，请检查参数',
  PACKAGE_NOT_FOUND: '所选固件包不存在、已被删除或不属于该产品',
  OTA_NOT_CONFIGURED: '平台未配置固件下载地址，暂时不能升级固件，请联系运维设置 CONDUIT_OTA_DOWNLOAD_BASE_URL',
  PACKAGE_DELETED: '固件包已删除，任务无法继续，请取消后用新包重建',
}

/** 把接口错误码转为中文说明；未映射的码返回 null */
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
    ['succeeded', '成功', c.succeeded],
    ['failed', '失败', c.failed],
    ['unknown', '结果未知', c.unknown],
    ['skipped', '跳过', c.skipped],
  ]
  return parts.map(([key, label, count]) => ({ key, label, count, percent: c.total > 0 ? (count / c.total) * 100 : 0 }))
}

/**
 * 灰度暂停的说明：首批 N 台已完成：成功 x、失败 y，确认后继续剩余 M 台。
 * 首批中「等上线」的设备处于执行中，既不在已完成里也不在剩余（待执行）里，只在 waitingOnline > 0 时另行注明。
 */
export function canaryPauseText(job: Pick<BatchJobView, 'canarySize' | 'counts' | 'waitingOnline'>): string {
  const c = job.counts
  let text = `首批 ${job.canarySize} 台已完成：成功 ${c.succeeded}、失败 ${c.failed}，确认后继续剩余 ${c.pending} 台`
  if (job.waitingOnline > 0) text += `（首批中 ${job.waitingOnline} 台离线，结果待上线后更新）`
  return text
}

/**
 * 阈值暂停的说明：用服务端判断暂停所用的样本（上次继续之后结束的设备）算失败率，并写明样本台数，
 * 避免与累计失败率混淆。
 */
export function thresholdPauseText(job: Pick<BatchJobView, 'failureThreshold' | 'thresholdSample'>): string {
  const s = job.thresholdSample
  const rate = sampleRate(s)
  return `失败率 ${rate ?? '—'}%（统计自上次继续后已结束的 ${s.finished} 台，失败 ${s.failed} 台）超过阈值 ${job.failureThreshold}%，已自动暂停；可确认后继续，或取消任务`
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
      return '执行身份已无权限，请由有权限的人继续'
    case 'PACKAGE_DELETED':
      return '固件包已删除，任务无法继续，请取消后用新包重建；已下发的设备结果继续跟踪'
    default:
      return '已手动暂停，点击「继续」后恢复执行'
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
  if (job.type === 'ROTATE_SECRET') return '生成新密钥并经 MQTT 加密下发'
  if (job.type === 'UPGRADE_FIRMWARE') {
    if (!job.targetVersion) return '固件包已删除'
    return `升级到 ${job.targetVersion}（单台有效期 ${p.timeoutMinutes ?? 60} 分钟）`
  }
  if (job.type === 'SET_DESIRED') {
    const entries = Object.entries(p.desired ?? {})
    return entries.length ? entries.map(([k, v]) => `${k} = ${String(v)}`).join('，') : '—'
  }
  const params = Object.entries(p.params ?? {})
  const tail = params.length ? `（${params.map(([k, v]) => `${k} = ${String(v)}`).join('，')}）` : ''
  return `${p.service ?? '—'}${tail}`
}

/** 圈选范围的中文：全部设备 / 项目 / 站点 / 资产 / 来自某任务 */
export function targetSummary(target: Record<string, unknown> | null): string {
  if (!target) return '—'
  const str = (k: string) => (typeof target[k] === 'string' ? (target[k] as string) : '')
  switch (target.type) {
    case 'PROJECT':
      return `项目：${str('projectName') || str('projectCode')}`
    case 'SITE':
      return `站点：${str('siteName') || str('siteCode')}`
    case 'ASSET':
      return `资产：${str('assetName') || str('assetCode')}`
    case 'JOB':
      return `来自任务「${str('fromJobName') || String(target.fromJobId ?? '')}」的失败与未知设备`
    default:
      return '本租户该产品的全部设备'
  }
}

/** 默认任务名称：「设期望值：powerLimit = 80（华东站，128 台）」，超过 64 字符时截断 */
export function defaultJobName(type: BatchJobType, content: string, scope: string, count: number): string {
  const name = `${JOB_TYPE_LABELS[type]}：${content}（${scope}，${count} 台）`
  return name.length > 64 ? `${name.slice(0, 63)}…` : name
}

/** 设备明细里 refId 列的标题：影子版本 / 指令 id / 轮换 id / 升级 id（按类型分派，新增类型须在此登记） */
export function refColumnLabel(type: BatchJobType): string {
  switch (type) {
    case 'SET_DESIRED':
      return '影子版本'
    case 'INVOKE_SERVICE':
      return '指令 id'
    case 'ROTATE_SECRET':
      return '轮换 id'
    case 'UPGRADE_FIRMWARE':
      return '升级 id'
  }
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
  return `${s.name}（${s.identifier}）`
}
