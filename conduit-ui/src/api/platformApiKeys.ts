/**
 * 平台密钥 REST 调用（V0.7-A 补充：平台密钥，/api/v1/platform/api-keys）：只有平台管理员本人能用，所有平台管理员共同管理全部密钥。
 * 视图、分页与调用记录的形状同租户 API 密钥（api/apiKeys），其中 user 为创建人，expiresAt 一定有值。
 * 完整密钥文本只在创建响应的 token 中出现一次，调用方只能放在局部状态里。
 */
import { http } from './client'
import type { ApiCall, ApiCallQuery, ApiKey, ApiKeyCreated, ApiKeyCreateInput, ApiKeyPage, ApiKeyStatus } from './apiKeys'
import type { PageView } from './types'

const BASE = '/api/v1/platform/api-keys'

/** 列表的筛选与分页；keyword 匹配名称或 keyId */
export interface PlatformApiKeyQuery {
  keyword?: string
  status?: ApiKeyStatus
  page: number
  size: number
}

/** 全部平台密钥（含已吊销、已过期），按创建时间倒序 */
export async function listPlatformApiKeys(query: PlatformApiKeyQuery): Promise<ApiKeyPage> {
  return (await http.get<ApiKeyPage>(BASE, { params: query })).data
}

/** 创建平台密钥；expiresInDays 只能是 7 / 30 / 60 / 90 */
export async function createPlatformApiKey(body: ApiKeyCreateInput): Promise<ApiKeyCreated> {
  return (await http.post<ApiKeyCreated>(BASE, body)).data
}

/** 吊销任一把未吊销的平台密钥；已吊销 409 API_KEY_REVOKED */
export async function revokePlatformApiKey(id: number): Promise<ApiKey> {
  return (await http.post<ApiKey>(`${BASE}/${id}/revoke`)).data
}

/** 平台密钥的调用记录，按时间倒序 */
export async function listPlatformApiKeyCalls(id: number, query: ApiCallQuery): Promise<PageView<ApiCall>> {
  return (await http.get<PageView<ApiCall>>(`${BASE}/${id}/calls`, { params: query })).data
}
