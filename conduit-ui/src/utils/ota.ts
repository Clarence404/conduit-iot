/**
 * OTA 固件升级的显示文案与纯函数（V0.4-C spec 7）：字节数格式化、升级状态与步骤的中文、升级记录的状态标签与结束原因、
 * 版本号与校验值的前端规则（与服务端一致）、SHA-256 缩写、接口错误码的中文。界面只用这里的结果，不在组件里散落文案。
 */
import type { TagType } from './commandStatus'

/** 固件包大小上限（与服务端 conduit.ota.max-package-bytes 默认值一致） */
export const MAX_PACKAGE_BYTES = 64 * 1024 * 1024
/** 单台升级有效期（分钟）的范围与默认值 */
export const UPGRADE_TIMEOUT_MIN = 5
export const UPGRADE_TIMEOUT_MAX = 1440
export const UPGRADE_TIMEOUT_DEFAULT = 60

const KIB = 1024
const MIB = 1024 * 1024

/**
 * 字节数的可读形式：不足 1 KiB 用 B；否则 KiB / MiB 保留 1 位小数（四舍五入后达到 1024.0 KiB 的改用 MiB）。
 * 负数或非数字为「—」。
 */
export function formatBytes(n: number): string {
  if (!Number.isFinite(n) || n < 0) return '—'
  if (n < KIB) return `${n} B`
  const kib = Math.round((n / KIB) * 10) / 10
  if (kib < 1024) return `${kib.toFixed(1)} KiB`
  return `${(Math.round((n / MIB) * 10) / 10).toFixed(1)} MiB`
}

const STEP_LABELS: Record<string, string> = {
  DOWNLOADING: '下载中',
  VERIFYING: '校验中',
  INSTALLING: '安装中',
}

const FINAL_LABELS: Record<string, string> = {
  SUCCEEDED: '成功',
  FAILED: '失败',
  TIMED_OUT: '结果未知',
  CANCELLED: '已取消',
}

/**
 * 进行中升级的显示状态：已通知 → 等待设备响应；升级中按步骤为下载中 / 校验中 / 安装中（没有步骤为「升级中」）；
 * 结束状态为成功 / 失败 / 结果未知 / 已取消；未知状态原样返回。
 */
export function upgradeStateLabel(state: string, step: string | null | undefined): string {
  if (state === 'NOTIFIED') return '等待设备响应'
  if (state === 'IN_PROGRESS') return (step && STEP_LABELS[step]) || '升级中'
  return FINAL_LABELS[state] ?? state
}

const STATE_META: Record<string, { label: string; tagType: TagType }> = {
  NOTIFIED: { label: '已通知', tagType: 'primary' },
  IN_PROGRESS: { label: '升级中', tagType: 'primary' },
  SUCCEEDED: { label: '成功', tagType: 'success' },
  FAILED: { label: '失败', tagType: 'danger' },
  TIMED_OUT: { label: '结果未知', tagType: 'warning' },
  CANCELLED: { label: '已取消', tagType: 'info' },
}

/** 升级记录的状态标签（已通知 / 升级中 / 成功 / 失败 / 结果未知 / 已取消）与颜色；未知状态原样显示 */
export function upgradeStateMeta(state: string): { label: string; tagType: TagType } {
  return STATE_META[state] ?? { label: state, tagType: 'info' }
}

/** 是否进行中（令牌有效、可取消）：只有 NOTIFIED 与 IN_PROGRESS */
export function isUpgradeActive(state: string): boolean {
  return state === 'NOTIFIED' || state === 'IN_PROGRESS'
}

const REASONS: Record<string, string> = {
  SUPERSEDED: '已被新的升级取代',
  RETIRED: '设备已退役',
  DISABLED: '设备已停用',
  DISPATCH_FAILED: '下发失败',
  NO_ACK: '设备未响应升级',
  NO_RESULT: '有效期内没有结果',
}

/**
 * 升级结束原因的中文；没有原因为「—」，未知代码原样返回。
 * @param lateResult 结果未知之后被设备上报的目标版本改写为成功：在原因后注明
 */
export function upgradeReasonText(reason: string | null | undefined, lateResult = false): string {
  const text = reason ? (REASONS[reason] ?? reason) : '—'
  return lateResult && reason ? `${text}（之后设备上报了目标版本）` : text
}

/** 版本号规则（与服务端一致）：字母或数字开头，只含字母、数字和 . _ + -，最多 32 位 */
const VERSION_PATTERN = /^[0-9A-Za-z][0-9A-Za-z._+-]{0,31}$/
/** 版本号不合规时的提示 */
export const VERSION_HINT = '版本号以字母或数字开头，只含字母、数字和 . _ + -，最多 32 位'

/** 版本号是否合规 */
export function validVersion(v: string): boolean {
  return VERSION_PATTERN.test(v)
}

/** 填写的 SHA-256 是否为 64 位十六进制（不区分大小写） */
export function validSha256(v: string): boolean {
  return /^[0-9a-fA-F]{64}$/.test(v)
}

/** SHA-256 的前 12 位，用于列表展示（全文可复制） */
export function shortSha(sha: string): string {
  return sha.slice(0, 12)
}

const ERRORS: Record<string, string> = {
  CHECKSUM_MISMATCH: '文件的 SHA-256 与填写的校验值不一致，请确认选择的文件是否正确',
  PACKAGE_VERSION_EXISTS: '该产品已有同版本的固件包，请换一个版本号',
  FILE_TOO_LARGE: '固件文件不能超过 64 MiB',
  EMPTY_FILE: '固件文件不能为空',
  STAGING_NOT_FOUND: '上传的文件已过期或不存在，请重新选择文件',
  PACKAGE_IN_USE: '该固件包正被进行中的升级使用，升级结束（或取消）后才能删除',
  PACKAGE_NOT_FOUND: '固件包不存在或已被删除',
  ALREADY_AT_VERSION: '设备已是此版本，无需升级',
  DEVICE_OFFLINE: '设备离线，无法升级固件',
  DEVICE_RETIRED: '设备已退役，不能升级固件',
  SUB_DEVICE_VIA_GATEWAY: '子设备经网关接入，不支持固件升级；请升级其所属网关',
  DEVICE_DISABLED: '设备已停用，不能升级固件',
  UPGRADE_STATE_CONFLICT: '升级已结束，不能取消',
  OTA_NOT_CONFIGURED: '平台未配置固件下载地址，暂时不能发起升级，请联系运维设置 CONDUIT_OTA_DOWNLOAD_BASE_URL',
  OTA_DISPATCH_FAILED: '升级通知下发失败，本次升级已作废，请重新发起',
}

/** OTA 接口错误码的中文；没有映射时返回 null（调用方退回服务端的 detail） */
export function otaErrorText(code: string | null): string | null {
  return code ? (ERRORS[code] ?? null) : null
}
