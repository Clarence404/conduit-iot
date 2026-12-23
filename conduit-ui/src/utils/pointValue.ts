/** 设备最新值（PointView）的显示文案：测点名称与带单位、小数位、枚举名称的取值。 */

import type { PointView } from '@/api/types'
import { formatValue } from './connection'
import { t } from '@/i18n'

/** 「名称（标识）」（括号样式按当前语言）；物模型中未定义时只显示标识 */
export function pointLabel(p: PointView): string {
  return p.name ? t('history.named', { name: p.name, identifier: p.identifier }) : p.identifier
}

/** 枚举显示标签；数值按小数位数格式化；有单位时追加单位 */
export function formatPointValue(p: PointView): string {
  if (p.enumLabel) {
    return p.enumLabel
  }
  const s =
    typeof p.value === 'number' && p.decimals !== null && p.decimals !== undefined
      ? p.value.toFixed(p.decimals)
      : formatValue(p.value)
  return p.unit ? `${s} ${p.unit}` : s
}
