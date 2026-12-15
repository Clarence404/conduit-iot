/** 告警规则的显示文案与纯函数：比较符、算法、方向的中文、各类型的判断说明、参数一行摘要、另填邮箱解析。界面只用这里的结果。 */
import type { AlarmRuleType } from '@/api/alarms'
import type { Comparator, DailyDirection, DailyMethod, DailyParams, OfflineParams, RuleView, ThresholdParams } from '@/api/alarmRules'
import type { DataType } from '@/api/types'
import { emailProblem } from '@/utils/accountRules'

/** 比较符的中文与符号 */
export const COMPARATORS: { value: Comparator; label: string; symbol: string }[] = [
  { value: 'GT', label: '大于', symbol: '>' },
  { value: 'GE', label: '大于等于', symbol: '≥' },
  { value: 'LT', label: '小于', symbol: '<' },
  { value: 'LE', label: '小于等于', symbol: '≤' },
  { value: 'EQ', label: '等于', symbol: '=' },
  { value: 'NE', label: '不等于', symbol: '≠' },
]

/** 按日累计算法的中文 */
export const DAILY_METHOD_LABELS: Record<DailyMethod, string> = {
  SUM: '当天上报值求和',
  DEVICE_TOTAL: '设备当日累计量（取当天最新一条）',
}

/** 按日累计方向的中文 */
export const DAILY_DIRECTION_LABELS: Record<DailyDirection, string> = { ABOVE: '超过', BELOW: '低于' }

/** 各规则类型的判断说明，显示在参数区上方 */
export const RULE_TYPE_HINTS: Record<AlarmRuleType, string> = {
  THRESHOLD:
    '属性满足比较条件并持续所填分钟数后开告警，不满足持续恢复分钟数后恢复。持续时间由数据证明，上报间隔长的设备会更晚触发；填 0 表示一满足就开。',
  OFFLINE: '设备下线后超过所填分钟数仍未上线则开告警，上线即恢复。从规则生效后的下一次下线开始计算，规则创建前已经离线的设备不会立即告警。',
  DAILY:
    '按设备所在站点时区的一天累计，与限值比较。超过上限：越限即开告警，当天结束时恢复；低于下限：当天结束后才判断（当天没有数据也算低于），之后某天达标才恢复。「设备当日累计量」适用于设备自己上报当日累计的属性，「当天上报值求和」适用于每条上报的增量。',
}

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
      const duration = p.durationMinutes > 0 ? `持续 ${p.durationMinutes} 分钟` : '立即触发'
      const recover = p.recoverMinutes > 0 ? `，恢复需持续 ${p.recoverMinutes} 分钟` : ''
      return `${p.property} ${symbol(p.op)} ${String(p.value)}，${duration}${recover}`
    }
    case 'OFFLINE':
      return `下线超过 ${(rule.params as OfflineParams).offlineMinutes} 分钟未上线`
    case 'DAILY': {
      const p = rule.params as DailyParams
      return `${p.property} 当日${p.method === 'SUM' ? '求和' : '累计'}${DAILY_DIRECTION_LABELS[p.direction]} ${p.limit}`
    }
  }
}

/** 把输入框内容（换行、逗号或分号分隔）拆成去空白、忽略大小写去重的邮箱列表 */
export function parseEmails(text: string): string[] {
  const seen = new Set<string>()
  const out: string[] = []
  for (const part of text.split(/[\s,;，；]+/)) {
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
  if (emails.length > 10) return '另填邮箱最多 10 个'
  const bad = emails.find((e) => emailProblem(e))
  return bad ? `邮箱格式不正确：${bad}` : ''
}
