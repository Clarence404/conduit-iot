/**
 * 数据推送 REST 调用与类型（V0.7-B，/api/v1/webhooks，与服务端 WebhookDtos 一致；需要租户级 push.manage）。
 * 签名密钥只在新建与重新生成的响应里出现一次，调用方只能放在局部状态，不得写入 store 或 localStorage。
 */
import { http } from './client'
import type { PageView } from './types'

/** 健康状态：未使用 / 正常 / 最近一次失败 / 异常（正在试探）/ 停用 */
export type PushHealth = 'UNUSED' | 'NORMAL' | 'FAILING' | 'ABNORMAL' | 'DISABLED'
/** 推送记录状态 */
export type DeliveryStatus = 'PENDING' | 'SENT' | 'FAILED' | 'ABANDONED'
/** 告警级别 */
export type PushSeverity = 'CRITICAL' | 'MAJOR' | 'MINOR'

/** 推送；从不含签名密钥与 Authorization 的值 */
export interface Webhook {
  id: number
  name: string
  url: string
  onAlarm: boolean
  onHandling: boolean
  onPresence: boolean
  /** 空 = 全部级别 */
  severities: PushSeverity[]
  scope: { type: 'TENANT' | 'PROJECT' | 'SITE'; code: string | null; name: string | null }
  enabled: boolean
  hasAuthorization: boolean
  health: PushHealth
  lastError: string | null
  lastHttpStatus: number | null
  lastResultAt: string | null
  nextProbeAt: string | null
  pending: number
  failed: number
  version: number
  createdByName: string
  updatedByName: string
  createdAt: string
  updatedAt: string
}

/** 新建与修改；修改时 scope 与 expectedVersion 必填；authorization 省略保持原值、空串清除 */
export interface WebhookInput {
  name: string
  url: string
  onAlarm: boolean
  onHandling: boolean
  onPresence: boolean
  severities: PushSeverity[]
  scope: { type: 'TENANT' } | { projectCode: string } | { siteCode: string }
  authorization?: string
  expectedVersion?: number
}

/** 带签名密钥的响应 */
export interface WebhookSecret {
  webhook: Webhook
  secret: string
}

/** 测试结果 */
export interface WebhookTestResult {
  ok: boolean
  httpStatus: number | null
  error: string | null
  durationMs: number
}

/** 推送记录 */
export interface Delivery {
  id: number
  uid: string
  event: string
  /** 设备 Key；设备已删除或测试消息为 null */
  subject: string | null
  occurredAt: string
  status: DeliveryStatus
  attempts: number
  nextAttemptAt: string | null
  error: string | null
  httpStatus: number | null
  durationMs: number | null
  createdAt: string
  finishedAt: string | null
}

const BASE = '/api/v1/webhooks'

export const webhookApi = {
  list: () => http.get<Webhook[]>(BASE).then((r) => r.data),
  create: (input: WebhookInput) => http.post<WebhookSecret>(BASE, input).then((r) => r.data),
  update: (id: number, input: WebhookInput) => http.put<Webhook>(`${BASE}/${id}`, input).then((r) => r.data),
  remove: (id: number) => http.delete(`${BASE}/${id}`).then(() => undefined),
  enable: (id: number) => http.post<Webhook>(`${BASE}/${id}/enable`).then((r) => r.data),
  disable: (id: number) => http.post<Webhook>(`${BASE}/${id}/disable`).then((r) => r.data),
  rotateSecret: (id: number) => http.post<WebhookSecret>(`${BASE}/${id}/rotate-secret`).then((r) => r.data),
  test: (id: number) => http.post<WebhookTestResult>(`${BASE}/${id}/test`).then((r) => r.data),
  deliveries: (id: number, params: { status?: DeliveryStatus; page: number; size: number }) =>
    http.get<PageView<Delivery>>(`${BASE}/${id}/deliveries`, { params }).then((r) => r.data),
  delivery: (id: number, deliveryId: number) =>
    http.get<{ delivery: Delivery; body: string | null }>(`${BASE}/${id}/deliveries/${deliveryId}`).then((r) => r.data),
  resend: (id: number, deliveryId: number) =>
    http.post<Delivery>(`${BASE}/${id}/deliveries/${deliveryId}/resend`).then((r) => r.data),
  resendFailed: (id: number) => http.post<{ count: number }>(`${BASE}/${id}/deliveries/resend-failed`).then((r) => r.data),
}
