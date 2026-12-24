/**
 * 仪表盘组件的取值与显示（V0.6-A spec 5.3、缺测语义）：从最新值表取某设备某属性、按组件配置覆盖单位与小数位格式化、
 * 阈值级别判断。null = 未上报，显示「—」，不补 0；枚举 / 布尔显示文字，阈值只对数值启用。
 */
import type { LatestBatchValue } from '@/api/types'
import type { WidgetThresholds } from '@/api/dashboards'
import type { LatestEntry } from '@/composables/useDashboardData'
import { formatValue } from './connection'
import { t } from '@/i18n'

/** 缺测占位 */
export const DASH = '—'
/** 设备查不到（不存在、其他租户、无权，不区分）时的提示 */
export function noAccess(): string {
  return t('dashboard.widget.noAccess')
}

/** 范围对象不存在或无权时的提示 */
export function scopeNotFound(): string {
  return t('dashboard.widget.scopeNotFound')
}

/** 组件对显示的覆盖：unit 空串视为未给（取物模型单位） */
export interface DisplayOverride {
  unit?: string
  decimals?: number
}

/** 取某属性的最新值；设备未取到、查不到或失败时为 undefined */
export function findValue(entry: LatestEntry | undefined, property: string): LatestBatchValue | undefined {
  return typeof entry === 'object' ? entry.values.find((v) => v.identifier === property) : undefined
}

/** 生效的单位：组件配置优先（非空），否则物模型；都没有为空串 */
export function unitOf(v: LatestBatchValue | undefined, o: DisplayOverride): string {
  return o.unit ? o.unit : (v?.unit ?? '')
}

/** 是否按数值处理（阈值、量程只对数值启用） */
export function isNumeric(v: LatestBatchValue | undefined): v is LatestBatchValue & { value: number } {
  return !!v && typeof v.value === 'number' && v.type !== 'ENUM' && v.type !== 'BOOL'
}

/**
 * 值文本（不含单位）：未上报「—」；枚举有定义显示文字；布尔「是 / 否」；数值按组件或物模型小数位。
 */
export function valueText(v: LatestBatchValue | undefined, o: DisplayOverride = {}): string {
  if (!v || v.value === null || v.value === undefined) return DASH
  if (v.enumLabel) return v.enumLabel
  if (typeof v.value === 'boolean') return v.value ? t('common.yes') : t('common.no')
  if (v.type === 'BOOL' && (v.value === 1 || v.value === 0)) return v.value === 1 ? t('common.yes') : t('common.no')
  if (typeof v.value === 'number') {
    const decimals = o.decimals ?? v.decimals
    return decimals !== null && decimals !== undefined ? v.value.toFixed(decimals) : formatValue(v.value)
  }
  return String(v.value)
}

/** 数值文本（GAUGE、BAR 标注用）：按小数位格式化，null 为「—」 */
export function numberText(value: number | null, decimals: number | null | undefined): string {
  if (value === null) return DASH
  return decimals !== null && decimals !== undefined ? value.toFixed(decimals) : formatValue(value)
}

/** 阈值级别 */
export type ThresholdLevel = 'normal' | 'warning' | 'critical'

/**
 * 阈值级别：ABOVE 时值 ≥ critical 为 critical、≥ warning 为 warning；BELOW 时 ≤ 同理。没有阈值或值为 null 时为 normal。
 */
export function thresholdLevel(value: number | null, t: WidgetThresholds | undefined): ThresholdLevel {
  if (value === null || !t) return 'normal'
  const crossed = (limit: number | null | undefined) =>
    limit !== null && limit !== undefined && (t.direction === 'ABOVE' ? value >= limit : value <= limit)
  if (crossed(t.critical)) return 'critical'
  if (crossed(t.warning)) return 'warning'
  return 'normal'
}

/** 阈值级别对应的颜色（CSS 变量，深色主题可读） */
export const LEVEL_COLORS: Record<ThresholdLevel, string> = {
  normal: 'var(--el-text-color-primary)',
  warning: 'var(--el-color-warning)',
  critical: 'var(--el-color-danger)',
}

/**
 * 读取 CSS 变量的当前值（ECharts 画在 canvas 上，不能直接用 var(...)）；读不到时用 fallback。
 * 主题切换时图表整体重建，重建时重新读取。
 */
export function cssVar(name: string, fallback: string): string {
  if (typeof document === 'undefined') return fallback
  const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim()
  return v || fallback
}
