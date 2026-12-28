/** 历史页的时间范围：快捷范围、框选缩放范围、自定义范围校验与聚合桶文案（文字经词条 history.* 在读取时取得） */
import { t } from '@/i18n'

/** 半开区间 [from, to)，毫秒 */
export interface TimeRange {
  from: number
  to: number
}

export type QuickRangeKey = '1h' | '6h' | '24h' | '7d' | '30d'

const HOUR = 3_600_000
const DAY = 24 * HOUR

/** 生成一个快捷范围；label 是取值器，读取时按当前语言取词条 */
function quickItem(key: QuickRangeKey, ms: number) {
  return {
    key,
    ms,
    get label() {
      return t(`history.quick.${key}`)
    },
  }
}

/** 快捷范围，顺序即按钮顺序 */
export const QUICK_RANGES: readonly { key: QuickRangeKey; label: string; ms: number }[] = [
  quickItem('1h', HOUR),
  quickItem('6h', 6 * HOUR),
  quickItem('24h', DAY),
  quickItem('7d', 7 * DAY),
  quickItem('30d', 30 * DAY),
]

export const DEFAULT_QUICK_RANGE: QuickRangeKey = '1h'
/** 接口允许的最小跨度 1 分钟 */
export const MIN_SPAN_MS = 60_000
/** 接口允许的最大跨度 30 天 */
export const MAX_SPAN_MS = 30 * DAY

/** 超过一天的范围多久自动重查一次 */
export const LONG_RANGE_REFRESH_MS = 5 * 60_000

/**
 * 自动重查的间隔：一天以内 30 秒，更长的 5 分钟。长范围每个点代表十几分钟到一小时，30 秒内看不出变化，
 * 而一次查询要读几天到几十天的数据，查得太勤会让时序库一直满载。
 */
export function refreshIntervalMs(spanMs: number): number {
  return spanMs <= DAY ? 30_000 : LONG_RANGE_REFRESH_MS
}

/** 以 now 为终点的快捷范围 */
export function quickRange(key: QuickRangeKey, now: number): TimeRange {
  const item = QUICK_RANGES.find((r) => r.key === key) ?? QUICK_RANGES[0]
  return { from: now - item.ms, to: now }
}

/**
 * 框选缩放得到的查询范围：起止向外取整到毫秒（允许反向框选）；不足 1 分钟时保留起点、向后补足到 1 分钟。
 */
export function zoomTo(start: number, end: number): TimeRange {
  const from = Math.floor(Math.min(start, end))
  const to = Math.max(Math.ceil(Math.max(start, end)), from + MIN_SPAN_MS)
  return { from, to }
}

/** 自定义范围的校验：返回给用户看的错误文案，合法时返回 null */
export function rangeError(range: TimeRange): string | null {
  if (range.from >= range.to) {
    return t('history.startBeforeEnd')
  }
  if (range.to - range.from < MIN_SPAN_MS) {
    return t('history.spanTooShort')
  }
  if (range.to - range.from > MAX_SPAN_MS) {
    return t('history.spanTooLong')
  }
  return null
}

/** 聚合桶宽的文案，取能整除的最大单位，如 60000 →「1 分钟」 */
export function bucketLabel(ms: number): string {
  if (ms % HOUR === 0) {
    return t('history.hours', { n: ms / HOUR })
  }
  if (ms % 60_000 === 0) {
    return t('history.minutes', { n: ms / 60_000 })
  }
  return t('history.seconds', { n: ms / 1000 })
}
