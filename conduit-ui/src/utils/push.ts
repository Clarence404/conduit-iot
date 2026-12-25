/** 数据推送页共用的文案与地址校验（V0.7-B）。 */
import type { DataForward } from '@/api/dataForwards'
import type { Webhook } from '@/api/webhooks'
import { t } from '@/i18n'

/** 有词条的失败类别；其余原样显示 */
const ERRORS = [
  'BLOCKED_ADDRESS',
  'DNS_FAILED',
  'CONNECT_FAILED',
  'TIMEOUT',
  'TLS_FAILED',
  'SECRET_UNREADABLE',
  'SOURCE_DELETED',
  'EXPIRED',
  'BACKLOG',
  'DISABLED',
  'AUTH_FAILED',
  'TOPIC_NOT_FOUND',
  'REJECTED',
] as const

/** 失败类别的说明；对方返回了状态码时写出状态码 */
export function pushErrorText(error: string | null, httpStatus: number | null): string {
  if (!error) return ''
  if (error === 'HTTP_STATUS') return t('push.error.HTTP_STATUS', { status: httpStatus ?? '—' })
  const known = ERRORS.find((e) => e === error)
  return known ? t(`push.error.${known}`) : error
}

/** 事件名（alarm.opened 等）的说明；不认识的原样显示 */
export function pushEventText(event: string): string {
  switch (event) {
    case 'alarm.opened':
      return t('push.event.opened')
    case 'alarm.recovered':
      return t('push.event.recovered')
    case 'alarm.acknowledged':
      return t('push.event.acknowledged')
    case 'alarm.closed':
      return t('push.event.closed')
    case 'alarm.reopened':
      return t('push.event.reopened')
    case 'device.online':
      return t('push.event.online')
    case 'device.offline':
      return t('push.event.offline')
    case 'test':
      return t('push.event.test')
    default:
      return event
  }
}

/** 列表里只显示主机名（完整地址可能带令牌参数） */
export function pushHost(url: string): string {
  try {
    return new URL(url).host
  } catch {
    return url
  }
}

/** 推送内容的说明，如「告警开启与恢复、设备上下线」 */
export function pushContentText(w: Pick<Webhook, 'onAlarm' | 'onHandling' | 'onPresence'>): string {
  return [w.onAlarm && t('push.onAlarm'), w.onHandling && t('push.onHandling'), w.onPresence && t('push.onPresence')]
    .filter(Boolean)
    .join(t('common.listSeparator'))
}

/** 地址格式：完整的 http / https 地址，不含用户名密码与片段（能否推送由服务端判断） */
export function isPushUrl(value: string): boolean {
  try {
    const u = new URL(value)
    return (u.protocol === 'https:' || u.protocol === 'http:') && !u.username && !u.password && !u.hash && value.length <= 1024
  } catch {
    return false
  }
}

/** 转发目标：HTTP 只显示主机名，Kafka 与 MQTT 显示服务器与主题 */
export function forwardTarget(f: Pick<DataForward, 'type' | 'url' | 'servers'>): string {
  return f.type === 'HTTP' ? pushHost(f.url ?? '') : (f.servers ?? '')
}

/** 失败类别的说明；转发中「积压」「停用」「凭据」的含义与事件推送不同 */
export function forwardErrorText(error: string | null, httpStatus: number | null): string {
  if (error === 'BACKLOG' || error === 'DISABLED' || error === 'SECRET_UNREADABLE' || error === 'BODY_LOST') return t(`forward.error.${error}`)
  return pushErrorText(error, httpStatus)
}

/** 服务器地址格式：主机:端口，逗号分隔，最多 max 个（能否连接由服务端判断） */
export function isServerList(value: string, max: number): boolean {
  const all = value.split(',').map((s) => s.trim()).filter(Boolean)
  return (
    all.length >= 1 &&
    all.length <= max &&
    all.every((s) => {
      const m = /^([A-Za-z0-9._-]+|\[[0-9A-Fa-f:.]+]):(\d{1,5})$/.exec(s)
      return m !== null && Number(m[2]) >= 1 && Number(m[2]) <= 65535
    })
  )
}
