/** 告警规则的显示文案与纯函数：比较符、算法、方向的文字（词条 alarmRule.*，按当前语言）、各类型的判断说明、参数一行摘要、另填邮箱解析。界面只用这里的结果。 */
import type { AlarmRuleType } from '@/api/alarms'
import type { Comparator, DailyDirection, DailyMethod, DailyParams, OfflineParams, RuleView, ThresholdParams } from '@/api/alarmRules'
import type { DataType } from '@/api/types'
import { emailProblem } from '@/utils/accountRules'
import { t } from '@/i18n'
import { lazyLabels } from '@/i18n/lazyLabels'

/** 比较符与符号；label 读取时按当前语言取文字 */
export const COMPARATORS: { value: Comparator; readonly label: string; symbol: string }[] = (
  [
    ['GT', '>'],
    ['GE', '≥'],
    ['LT', '<'],
    ['LE', '≤'],
    ['EQ', '='],
    ['NE', '≠'],
  ] as [Comparator, string][]
).map(([value, symbol]) => ({
  value,
  symbol,
  get label() {
    return t(`alarmRule.comparator.${value}`)
  },
}))

/** 按日累计算法的文字 */
export const DAILY_METHOD_LABELS: Record<DailyMethod, string> = lazyLabels(['SUM', 'DEVICE_TOTAL'], 'alarmRule.method')

/** 按日累计方向的文字 */
export const DAILY_DIRECTION_LABELS: Record<DailyDirection, string> = lazyLabels(['ABOVE', 'BELOW'], 'alarmRule.direction')

/** 各规则类型的判断说明，显示在参数区上方 */
export const RULE_TYPE_HINTS: Record<AlarmRuleType, string> = lazyLabels(['THRESHOLD', 'OFFLINE', 'DAILY'], 'alarmRule.hint')

/** 阈值规则可选的属性类型（排除文本）；按日累计只列数值 */
export function allowedPropertyTypes(type: AlarmRuleType): DataType[] {
  if (type === 'THRESHOLD') return ['DOUBLE', 'INT', 'BOOL', 'ENUM']
  if (type === 'DAILY') return ['DOUBLE', 'INT']
  return []
}

/** 比较符可选项：BOOL / ENUM 属性只允许等于 / 不等于 */
export function comparatorOptions(dataType: DataType | undefined) {
  return dataType === 'BOOL' || dataType === 'ENUM' ? COMPARATORS.filter((c) => c.value === 'EQ' || c.value === 'NE') : COMPARATORS
}

/** 比较符的符号 */
function symbol(op: Comparator): string {
  return COMPARATORS.find((c) => c.value === op)?.symbol ?? op
}

/** 规则参数的一行摘要，用于规则列表 */
export function ruleSummary(rule: Pick<RuleView, 'type' | 'params'>): string {
  switch (rule.type) {
    case 'THRESHOLD': {
      const p = rule.params as ThresholdParams
      const duration = p.durationMinutes > 0 ? t('alarmRule.summary.duration', { n: p.durationMinutes }) : t('alarmRule.summary.immediate')
      const recover = p.recoverMinutes > 0 ? t('alarmRule.summary.recover', { n: p.recoverMinutes }) : ''
      return t('alarmRule.summary.threshold', { property: p.property, op: symbol(p.op), value: String(p.value), duration, recover })
    }
    case 'OFFLINE':
      return t('alarmRule.summary.offline', { n: (rule.params as OfflineParams).offlineMinutes })
    case 'DAILY': {
      const p = rule.params as DailyParams
      return t('alarmRule.summary.daily', {
        property: p.property,
        method: t(p.method === 'SUM' ? 'alarmRule.summary.sum' : 'alarmRule.summary.total'),
        direction: t(p.direction === 'ABOVE' ? 'alarmRule.summary.above' : 'alarmRule.summary.below'),
        limit: String(p.limit),
      })
    }
  }
}

/** 把输入框内容（换行、逗号或分号分隔）拆成去空白、忽略大小写去重的邮箱列表 */
export function parseEmails(text: string): string[] {
  const seen = new Set<string>()
  const out: string[] = []
  for (const part of text.split(/[\s,;\uff0c\uff1b]+/)) {
    const v = part.trim()
    if (v && !seen.has(v.toLowerCase())) {
      seen.add(v.toLowerCase())
      out.push(v)
    }
  }
  return out
}

/** 另填邮箱的就地校验：最多 10 个，格式须合法；通过返回空串 */
export function extraEmailsProblem(emails: string[]): string {
  if (emails.length > 10) return t('alarmRule.emails.tooMany')
  const bad = emails.find((e) => emailProblem(e))
  return bad ? t('alarmRule.emails.invalid', { email: bad }) : ''
}
