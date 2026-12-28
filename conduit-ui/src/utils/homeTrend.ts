/** 首页与平台首页共用：每小时 / 每天的柱状图与「比昨日同时段」文案。没有统计的点留空，不画成 0。 */
import type { EChartsCoreOption } from 'echarts/core'
import type { TrendPoint, Uplink } from '@/api/overview'
import { intlLocale, t } from '@/i18n'

export const HOUR_FORMAT: Intl.DateTimeFormatOptions = { hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }
/** 「天」固定按北京时间，与服务端一致 */
export const DAY_FORMAT: Intl.DateTimeFormatOptions = { month: '2-digit', day: '2-digit', timeZone: 'Asia/Shanghai' }

export function trendChart(points: TrendPoint[], format: Intl.DateTimeFormatOptions, name: string): EChartsCoreOption {
  const f = new Intl.DateTimeFormat(intlLocale(), format)
  return {
    grid: { left: 8, right: 12, top: 12, bottom: 4, containLabel: true },
    tooltip: { trigger: 'axis' },
    xAxis: { type: 'category', data: points.map((p) => f.format(p.at)), axisTick: { show: false } },
    yAxis: { type: 'value', minInterval: 1, splitNumber: 3 },
    series: [{ type: 'bar', name, data: points.map((p) => p.count), barMaxWidth: 28 }],
  }
}

/** 与昨天同时段相比；还没有统计、昨天的数据不全或为 0 时说明原因 */
export function compareText(u: Uplink | null): string {
  if (!u || u.today === null) return t('home.collecting')
  if (u.todayDone === null || !u.yesterdaySameTime) return t('home.noCompare')
  const pct = Math.round((u.todayDone / u.yesterdaySameTime - 1) * 100)
  return t('home.compare', { pct: `${pct > 0 ? '+' : ''}${pct}%` })
}
