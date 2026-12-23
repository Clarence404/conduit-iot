/**
 * OTA 固件升级的显示文案与纯函数（V0.4-C spec 7）：字节数格式化、升级状态与步骤、升级记录的状态标签与结束原因、
 * 版本号与校验值的前端规则（与服务端一致）、SHA-256 缩写、需要界面额外说明的接口错误码。文字在调用时经词条 firmware.* 取得。
 */
import type { TagType } from './commandStatus'
import { t } from '@/i18n'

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

const STEPS = ['DOWNLOADING', 'VERIFYING', 'INSTALLING']

const STATE_TAGS: Record<string, TagType> = {
  NOTIFIED: 'primary',
  IN_PROGRESS: 'primary',
  SUCCEEDED: 'success',
  FAILED: 'danger',
  TIMED_OUT: 'warning',
  CANCELLED: 'info',
}

/**
 * 进行中升级的显示状态：已通知 → 等待设备响应；升级中按步骤为下载中 / 校验中 / 安装中（没有步骤为「升级中」）；
 * 结束状态为成功 / 失败 / 结果未知 / 已取消；未知状态原样返回。
 */
export function upgradeStateLabel(state: string, step: string | null | undefined): string {
  if (state === 'NOTIFIED') return t('firmware.waiting')
  if (state === 'IN_PROGRESS') return step && STEPS.includes(step) ? t(`firmware.step.${step}`) : t('firmware.upgrading')
  return state in STATE_TAGS ? t(`firmware.state.${state}`) : state
}

/** 升级记录的状态标签（已通知 / 升级中 / 成功 / 失败 / 结果未知 / 已取消）与颜色；未知状态原样显示 */
export function upgradeStateMeta(state: string): { label: string; tagType: TagType } {
  const tagType = STATE_TAGS[state]
  return tagType ? { label: t(`firmware.state.${state}`), tagType } : { label: state, tagType: 'info' }
}

/** 是否进行中（令牌有效、可取消）：只有 NOTIFIED 与 IN_PROGRESS */
export function isUpgradeActive(state: string): boolean {
  return state === 'NOTIFIED' || state === 'IN_PROGRESS'
}

const REASONS = ['SUPERSEDED', 'RETIRED', 'DISABLED', 'DISPATCH_FAILED', 'NO_ACK', 'NO_RESULT']

/**
 * 升级结束原因的文字；没有原因为「—」，未知代码原样返回。
 * @param lateResult 结果未知之后被设备上报的目标版本改写为成功：在原因后注明
 */
export function upgradeReasonText(reason: string | null | undefined, lateResult = false): string {
  if (!reason) return '—'
  const text = REASONS.includes(reason) ? t(`firmware.reason.${reason}`) : reason
  return lateResult ? t('firmware.lateResult', { reason: text }) : text
}

/** 版本号规则（与服务端一致）：字母或数字开头，只含字母、数字和 . _ + -，最多 32 位 */
const VERSION_PATTERN = /^[0-9A-Za-z][0-9A-Za-z._+-]{0,31}$/
/** 版本号不合规时的提示 */
export function versionHint(): string {
  return t('firmware.versionHint')
}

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

/**
 * 需要界面额外说明（下一步该怎么做）的错误码；其他错误码直接显示服务端已本地化的 detail。
 */
const ERROR_EXTRAS = ['PACKAGE_VERSION_EXISTS', 'PACKAGE_IN_USE', 'SUB_DEVICE_VIA_GATEWAY', 'OTA_NOT_CONFIGURED']

/** 带额外说明的 OTA 错误文字；其他错误码返回 null（调用方退回服务端的 detail） */
export function otaErrorText(code: string | null): string | null {
  return code && ERROR_EXTRAS.includes(code) ? t(`firmware.errorExtra.${code}`) : null
}
