/**
 * api/apiKeys 测试（V0.7-A spec 9、10）：我的密钥与本租户密钥各端点的方法、路径与参数（去掉空筛选），
 * OpenAPI 文档经 axios 以 Blob 下载并固定保存为 conduit-openapi.json，错误 Blob 解析为 ProblemDetail 后抛出。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { AxiosError, AxiosHeaders } from 'axios'
import { http } from './client'
import { problemCode } from './errors'
import { downloadBlob } from '@/utils/download'
import {
  createApiKey,
  downloadOpenApi,
  fetchOpenApi,
  listMyApiKeyCalls,
  listMyApiKeys,
  listTenantApiKeyCalls,
  listTenantApiKeys,
  revokeMyApiKey,
  revokeTenantApiKey,
} from './apiKeys'

vi.mock('./client', () => ({ http: { get: vi.fn(), post: vi.fn() } }))
vi.mock('@/utils/download', () => ({ downloadBlob: vi.fn() }))

describe('api/apiKeys', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(http.get).mockResolvedValue({ data: { items: [], total: 0 }, headers: {} })
    vi.mocked(http.post).mockResolvedValue({ data: { id: 1 } })
  })

  it('calls my key endpoints', async () => {
    await listMyApiKeys(2, 10)
    expect(http.get).toHaveBeenCalledWith('/api/v1/me/api-keys', { params: { page: 2, size: 10 } })
    const body = { name: '集成', access: 'READ_ONLY' as const, rateLimit: 5, expiresInDays: null }
    await createApiKey(body)
    expect(http.post).toHaveBeenCalledWith('/api/v1/me/api-keys', body)
    await revokeMyApiKey(3)
    expect(http.post).toHaveBeenCalledWith('/api/v1/me/api-keys/3/revoke')
    await listMyApiKeyCalls(3, { status: '4xx', page: 1, size: 20 })
    expect(http.get).toHaveBeenCalledWith('/api/v1/me/api-keys/3/calls', { params: { status: '4xx', page: 1, size: 20 } })
  })

  it('calls the tenant key endpoints without empty filters', async () => {
    await listTenantApiKeys({ keyword: '', username: 'alice', status: 'REVOKED', page: 1, size: 10 })
    expect(http.get).toHaveBeenCalledWith('/api/v1/api-keys', { params: { username: 'alice', status: 'REVOKED', page: 1, size: 10 } })
    await revokeTenantApiKey(4)
    expect(http.post).toHaveBeenCalledWith('/api/v1/api-keys/4/revoke')
    await listTenantApiKeyCalls(4, { status: '', page: 2, size: 20 })
    expect(http.get).toHaveBeenCalledWith('/api/v1/api-keys/4/calls', { params: { page: 2, size: 20 } })
  })

  it('downloads the OpenAPI document as conduit-openapi.json', async () => {
    const blob = new Blob(['{}'])
    vi.mocked(http.get).mockResolvedValue({ data: blob, headers: {} })
    await downloadOpenApi()
    expect(http.get).toHaveBeenCalledWith('/api/v1/openapi.json', { params: {}, responseType: 'blob' })
    expect(downloadBlob).toHaveBeenCalledWith(blob, 'conduit-openapi.json')
  })

  it('fetches the OpenAPI document as JSON for the in-app docs page', async () => {
    const spec = { openapi: '3.1.0', paths: {} }
    vi.mocked(http.get).mockResolvedValue({ data: spec, headers: {} })
    await expect(fetchOpenApi()).resolves.toEqual(spec)
    expect(http.get).toHaveBeenCalledWith('/api/v1/openapi.json')
  })

  it('unwraps a blob error from the document download', async () => {
    const config = { headers: new AxiosHeaders() }
    vi.mocked(http.get).mockRejectedValue(
      new AxiosError('fail', 'ERR_BAD_REQUEST', config, null, {
        status: 429, statusText: '', headers: {}, config,
        data: new Blob([JSON.stringify({ code: 'RATE_LIMITED', detail: '请求过于频繁' })]),
      }),
    )
    const err = await downloadOpenApi().catch((e: unknown) => e)
    expect(problemCode(err)).toBe('RATE_LIMITED')
    expect(downloadBlob).not.toHaveBeenCalled()
  })
})
