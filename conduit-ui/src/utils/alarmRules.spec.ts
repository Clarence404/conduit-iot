/** utils/alarmRules：比较符、算法、方向、判断说明与参数摘要按当前语言取文字（导入后切换语言仍生效）；邮箱解析支持中文分隔符。 */
import { describe, expect, it } from 'vitest'
import { COMPARATORS, DAILY_DIRECTION_LABELS, DAILY_METHOD_LABELS, RULE_TYPE_HINTS, extraEmailsProblem, parseEmails, ruleSummary } from './alarmRules'
import { setLocale } from '@/i18n'

const threshold = { type: 'THRESHOLD' as const, params: { property: 'oilTemp', op: 'GT' as const, value: 90, durationMinutes: 3, recoverMinutes: 2 } }
const daily = { type: 'DAILY' as const, params: { property: 'eday', method: 'SUM' as const, direction: 'BELOW' as const, limit: 5 } }

describe('utils/alarmRules', () => {
  it('labels and summaries follow the current language', () => {
    expect(ruleSummary(threshold)).toBe('oilTemp > 90，持续 3 分钟，恢复需持续 2 分钟')
    expect(ruleSummary(daily)).toBe('eday 当日求和低于 5')
    setLocale('en', { persist: false })
    expect(COMPARATORS[0].label).toBe('Greater than')
    expect(DAILY_METHOD_LABELS.SUM).toBe('Sum of values reported that day')
    expect(DAILY_DIRECTION_LABELS.ABOVE).toBe('Above')
    expect(RULE_TYPE_HINTS.OFFLINE).toContain('stays offline')
    expect(ruleSummary(threshold)).toBe('oilTemp > 90, for 3 min, recovers after 2 min')
    expect(ruleSummary(daily)).toBe('eday daily sum below 5')
    expect(ruleSummary({ type: 'OFFLINE', params: { offlineMinutes: 4 } })).toBe('Offline for more than 4 min')
    expect(extraEmailsProblem(['bad'])).toBe('Invalid email address format: bad')
  })

  it('splits emails on Chinese separators too', () => {
    expect(parseEmails('a@x.com，b@x.com；A@x.com')).toEqual(['a@x.com', 'b@x.com'])
  })
})
