/** 一段时间的长度文案：「N 分钟」「N 小时」「N 天」，取最大的单位、向下取整；不足 1 分钟按 1 分钟。 */
import { t } from '@/i18n'

export function durationText(ms: number): string {
  const minutes = Math.max(1, Math.floor(ms / 60_000))
  if (minutes < 60) return t('duration.minutes', minutes)
  const hours = Math.floor(minutes / 60)
  return hours < 24 ? t('duration.hours', hours) : t('duration.days', Math.floor(hours / 24))
}
