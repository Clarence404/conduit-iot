/** API 密钥页与组件测试共用的数据构造（V0.7-A）：密钥视图、分页、调用记录与带错误码的 Axios 错误。 */
import { AxiosError, type AxiosResponse } from 'axios'
import type { ApiCall, ApiKey, ApiKeyPage } from '@/api/apiKeys'

/** 一把有效的密钥，可用 patch 覆盖任意字段 */
export function apiKey(patch: Partial<ApiKey> = {}): ApiKey {
  return {
    id: 1,
    keyId: 'abcdefghijk2',
    name: '数据集成',
    access: 'READ_ONLY',
    rateLimit: 20,
    status: 'ACTIVE',
    expiresAt: '2027-12-23T00:00:00Z',
    expired: false,
    createdAt: '2026-12-23T00:00:00Z',
    createdByName: 'admin',
    lastUsedAt: '2026-12-23T01:00:00Z',
    lastUsedIp: '10.0.0.8',
    revokedAt: null,
    revokedByName: null,
    user: { username: 'admin', displayName: '管理员' },
    ...patch,
  }
}

/** 密钥分页；maxRateLimit 缺省 200 */
export function keyPage(items: ApiKey[], maxRateLimit = 200): ApiKeyPage {
  return { items, total: items.length, page: 1, size: 10, maxRateLimit }
}

/** 一条调用记录 */
export function apiCall(patch: Partial<ApiCall> = {}): ApiCall {
  return {
    id: 1,
    method: 'GET',
    path: '/api/v1/devices',
    status: 200,
    durationMs: 12,
    clientIp: '10.0.0.8',
    calledAt: '2026-12-23T01:00:00Z',
    ...patch,
  }
}

/** 带响应的 Axios 错误；不给 status 时为网络错误（没有响应） */
export function httpError(status?: number, data: Record<string, unknown> | null = null): AxiosError {
  const error = new AxiosError('boom')
  if (status !== undefined) error.response = { status, data } as AxiosResponse
  return error
}
