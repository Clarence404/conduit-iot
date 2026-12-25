/**
 * 数据转发 REST 调用与类型（V0.7-B 第二批，/api/v1/data-forwards，与服务端 ForwardDtos 一致；需要租户级 push.manage）。
 * 签名密钥只在新建与重新生成的响应里出现一次（只有 HTTP 有），调用方只能放在局部状态。
 */
import { http } from './client'
import type { PageView } from './types'
import type { DeliveryStatus, PushHealth, WebhookTestResult } from './webhooks'

/** 转发方式 */
export type ForwardType = 'HTTP' | 'KAFKA' | 'MQTT'
/** Kafka 认证方式 */
export type KafkaMechanism = 'PLAIN' | 'SCRAM-SHA-256' | 'SCRAM-SHA-512'

/** 转发；从不含签名密钥、Authorization 与密码的值 */
export interface DataForward {
  id: number
  name: string
  type: ForwardType
  url: string | null
  hasAuthorization: boolean
  servers: string | null
  topic: string | null
  tls: boolean | null
  mechanism: KafkaMechanism | null
  username: string | null
  hasPassword: boolean
  /** 空 = 全部产品 */
  productKey: string | null
  productName: string | null
  /** 空 = 全部测点 */
  properties: string[]
  scope: { type: 'TENANT' | 'PROJECT' | 'SITE'; code: string | null; name: string | null }
  enabled: boolean
  health: PushHealth
  lastError: string | null
  lastHttpStatus: number | null
  lastResultAt: string | null
  nextProbeAt: string | null
  /** 积压的数据条数 */
  pending: number
  oldestPendingAt: string | null
  /** 近 24 小时送达与失败的条数 */
  sent: number
  failed: number
  version: number
  createdByName: string
  updatedByName: string
  createdAt: string
  updatedAt: string
}

/** 新建与修改；与所选方式无关的字段须省略；凭据省略保持原值、空串清除；修改时 scope 与 expectedVersion 必填 */
export interface DataForwardInput {
  name: string
  type: ForwardType
  url?: string
  authorization?: string
  servers?: string
  topic?: string
  tls?: boolean
  mechanism?: KafkaMechanism
  username?: string
  password?: string
  productKey?: string
  properties?: string[]
  scope: { type: 'TENANT' } | { projectCode: string } | { siteCode: string }
  expectedVersion?: number
}

/** 一批的转发记录；available = 数据还在，可以查看，失败的可以重新发送 */
export interface ForwardBatch {
  id: number
  uid: string
  records: number
  firstTs: string
  lastTs: string
  status: DeliveryStatus
  available: boolean
  attempts: number
  nextAttemptAt: string | null
  error: string | null
  httpStatus: number | null
  durationMs: number | null
  createdAt: string
  finishedAt: string | null
}

/** 一小时的条数 */
export interface ForwardHour {
  hour: string
  sent: number
  failed: number
}

const BASE = '/api/v1/data-forwards'

export const dataForwardApi = {
  list: () => http.get<DataForward[]>(BASE).then((r) => r.data),
  create: (input: DataForwardInput) => http.post<{ forward: DataForward; secret: string | null }>(BASE, input).then((r) => r.data),
  update: (id: number, input: DataForwardInput) => http.put<DataForward>(`${BASE}/${id}`, input).then((r) => r.data),
  remove: (id: number) => http.delete(`${BASE}/${id}`).then(() => undefined),
  enable: (id: number) => http.post<DataForward>(`${BASE}/${id}/enable`).then((r) => r.data),
  disable: (id: number) => http.post<DataForward>(`${BASE}/${id}/disable`).then((r) => r.data),
  rotateSecret: (id: number) => http.post<{ forward: DataForward; secret: string }>(`${BASE}/${id}/rotate-secret`).then((r) => r.data),
  test: (id: number) => http.post<WebhookTestResult>(`${BASE}/${id}/test`).then((r) => r.data),
  stats: (id: number) => http.get<ForwardHour[]>(`${BASE}/${id}/stats`).then((r) => r.data),
  batches: (id: number, params: { status?: DeliveryStatus; page: number; size: number }) =>
    http.get<PageView<ForwardBatch>>(`${BASE}/${id}/batches`, { params }).then((r) => r.data),
  batch: (id: number, batchId: number) =>
    http.get<{ batch: ForwardBatch; records: unknown[] | null }>(`${BASE}/${id}/batches/${batchId}`).then((r) => r.data),
  resend: (id: number, batchId: number) => http.post<ForwardBatch>(`${BASE}/${id}/batches/${batchId}/resend`).then((r) => r.data),
  resendFailed: (id: number) => http.post<{ count: number }>(`${BASE}/${id}/batches/resend-failed`).then((r) => r.data),
}
