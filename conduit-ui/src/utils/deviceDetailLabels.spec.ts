/** 设备详情相关工具返回的文字随界面语言变化（模块级常量不得冻结语言）。 */
import { describe, expect, it } from 'vitest'
import { setLocale } from '@/i18n'
import { operatorText, reasonText, statusMeta } from './commandStatus'
import { remainingText, rotationReasonText, rotationStateMeta, rotationErrorText } from './credential'
import { bucketLabel, QUICK_RANGES, rangeError } from './historyRange'
import { pointText, seriesLabel, stateLabel } from './historyChart'
import { propertyCandidates } from './historyProperties'
import { toMetricCards } from './metricCards'
import { pointLabel } from './pointValue'
import type { CommandView, PropertyView, SeriesView } from '@/api/types'

const en = () => setLocale('en', { persist: false })
const series = { identifier: 'Ua', name: 'Voltage', dataType: 'BOOL', unit: null, decimals: null, enumItems: null, mode: 'RAW', points: [] } as SeriesView

describe('labels follow locale after switch', () => {
  it('command status', () => {
    expect(statusMeta('TIMED_OUT', null).label).toBe('结果未知')
    en()
    expect(statusMeta('TIMED_OUT', null).label).toBe('Result unknown')
    expect(statusMeta('NOT_SENT', 'EXPIRED_BEFORE_SEND').label).toBe('Not sent: Expired before sending')
    expect(reasonText('TAKEOVER_UNKNOWN')).toBe('Unconfirmed after takeover')
    expect(operatorText({ createdByName: 'a', impersonated: true } as CommandView)).toBe('a (via platform)')
  })

  it('rotation states, reasons and remaining time', () => {
    en()
    expect(rotationStateMeta('ACKED').label).toBe('Saved, awaiting reconnect')
    expect(rotationReasonText('NO_RECONNECT')).toBe('Device did not reconnect with the new secret')
    expect(remainingText('2026-12-04T02:05:00Z', Date.parse('2026-12-04T00:00:00Z'))).toBe('2 h 5 min left')
    expect(rotationErrorText('SUB_DEVICE_VIA_GATEWAY')).toContain('Reset secret')
  })

  it('history ranges, buckets, chart and candidates', () => {
    const range = QUICK_RANGES[0]
    const candidate = propertyCandidates([{ identifier: 'Ua', name: 'Voltage', dataType: 'DOUBLE' } as PropertyView], [])[0]
    expect(range.label).toBe('最近 1 小时')
    expect(candidate.label).toBe('Voltage（Ua）')
    en()
    expect(range.label).toBe('Last 1 hour')
    expect(candidate.label).toBe('Voltage (Ua)')
    expect(bucketLabel(60_000)).toBe('1 min')
    expect(rangeError({ from: 0, to: 1 })).toBe('The time span must be at least 1 minute')
    expect(seriesLabel(series)).toBe('Voltage (Ua)')
    expect(stateLabel(series, true)).toBe('Yes')
    expect(pointText(series, [0, null])).toBe('No data')
  })

  it('metric cards and point labels', () => {
    en()
    const point = { identifier: 'f', name: 'Flag', value: false, ts: 0, unit: null, decimals: null, enumLabel: null }
    expect(toMetricCards([point], [])[0].valueText).toBe('No')
    expect(pointLabel(point)).toBe('Flag (f)')
  })
})
