/**
 * API 密钥 REST 调用与类型（V0.7-A spec 9、10，与服务端 ApiKeyDtos / ApiCallDtos 一致）：
 * 自己的密钥 /api/v1/me/api-keys（列表、创建、吊销、调用记录；任何租户用户，平台管理员与代入 403 API_KEY_NOT_ALLOWED），
 * 本租户全部密钥 /api/v1/api-keys（列表、吊销、调用记录；需要租户级 apikey.manage），以及 OpenAPI 文档的下载与取回（接口文档页）。
 * 完整密钥文本只在创建响应的 token 中出现一次，调用方只能放在局部状态里，不得写入 store 或 localStorage。
 * 中文错误提示见 utils/apiKeyErrors.apiKeyErrorMessage。
 */
import { http } from './client'
import { fetchFile } from './exports'
import type { PageView } from './types'
import { downloadBlob } from '@/utils/download'

/** 访问级别：FULL 同用户权限（读写），READ_ONLY 只读 */
export type ApiKeyAccess = 'FULL' | 'READ_ONLY'
/** 密钥状态（过期由 expired 表示，状态仍为 ACTIVE） */
export type ApiKeyStatus = 'ACTIVE' | 'REVOKED'
/** 调用记录状态筛选：按状态码首位 */
export type ApiCallStatusClass = '2xx' | '4xx' | '5xx'

/** 密钥视图（两处同形，从不含 secret 或哈希）；时间为 ISO-8601 字符串 */
export interface ApiKey {
  id: number
  /** 12 位标识，显示为 cdk_<keyId>_… */
  keyId: string
  name: string
  access: ApiKeyAccess
  /** 每秒请求数上限 */
  rateLimit: number
  status: ApiKeyStatus
  /** 不过期时为 null */
  expiresAt: string | null
  /** 已过期（expiresAt 不晚于当前时刻） */
  expired: boolean
  createdAt: string
  createdByName: string | null
  lastUsedAt: string | null
  lastUsedIp: string | null
  revokedAt: string | null
  revokedByName: string | null
  /** 所属用户；用户已不存在时为 null */
  user: { username: string; displayName: string | null } | null
}

/** 密钥分页；maxRateLimit 为单把密钥可设的每秒请求数上限（创建对话框的限流上限） */
export interface ApiKeyPage extends PageView<ApiKey> {
  maxRateLimit: number
}

/** 创建响应：视图与只出现这一次的完整密钥文本 */
export interface ApiKeyCreated {
  key: ApiKey
  token: string
}

/** 创建请求；expiresInDays 为 30 / 90 / 365 / 730，null 为不过期 */
export interface ApiKeyCreateInput {
  name: string
  access: ApiKeyAccess
  rateLimit: number
  expiresInDays: number | null
}

/** 一条调用记录（不含查询串、请求体、响应体与头） */
export interface ApiCall {
  id: number
  method: string
  path: string
  status: number
  durationMs: number
  clientIp: string | null
  calledAt: string
}

/** 本租户密钥列表的筛选与分页；keyword 匹配名称或 keyId，空值不发送 */
export interface TenantApiKeyQuery {
  keyword?: string
  status?: ApiKeyStatus | ''
  username?: string
  page: number
  size: number
}

/** 调用记录的筛选与分页；status 为空表示全部 */
export interface ApiCallQuery {
  status?: ApiCallStatusClass | ''
  page: number
  size: number
}

/** 去掉空值（undefined、null、空串） */
function clean(query: object): Record<string, unknown> {
  return Object.fromEntries(Object.entries(query).filter(([, v]) => v !== undefined && v !== null && v !== ''))
}

/** 本人的全部密钥（含已吊销），按创建时间倒序 */
export async function listMyApiKeys(page: number, size: number): Promise<ApiKeyPage> {
  return (await http.get<ApiKeyPage>('/api/v1/me/api-keys', { params: { page, size } })).data
}

/** 为自己创建密钥；响应中的 token 只出现这一次 */
export async function createApiKey(body: ApiKeyCreateInput): Promise<ApiKeyCreated> {
  return (await http.post<ApiKeyCreated>('/api/v1/me/api-keys', body)).data
}

/** 吊销本人的密钥；已吊销 409 API_KEY_REVOKED */
export async function revokeMyApiKey(id: number): Promise<ApiKey> {
  return (await http.post<ApiKey>(`/api/v1/me/api-keys/${id}/revoke`)).data
}

/** 本人密钥的调用记录，按时间倒序 */
export async function listMyApiKeyCalls(id: number, query: ApiCallQuery): Promise<PageView<ApiCall>> {
  return (await http.get<PageView<ApiCall>>(`/api/v1/me/api-keys/${id}/calls`, { params: clean(query) })).data
}

/** 本租户全部密钥（需要租户级 apikey.manage），视图带所属用户 */
export async function listTenantApiKeys(query: TenantApiKeyQuery): Promise<ApiKeyPage> {
  return (await http.get<ApiKeyPage>('/api/v1/api-keys', { params: clean(query) })).data
}

/** 吊销本租户任一把未吊销的密钥 */
export async function revokeTenantApiKey(id: number): Promise<ApiKey> {
  return (await http.post<ApiKey>(`/api/v1/api-keys/${id}/revoke`)).data
}

/** 本租户任一密钥的调用记录 */
export async function listTenantApiKeyCalls(id: number, query: ApiCallQuery): Promise<PageView<ApiCall>> {
  return (await http.get<PageView<ApiCall>>(`/api/v1/api-keys/${id}/calls`, { params: clean(query) })).data
}

/** 接口文档范围：tenant 为对租户 API 密钥开放的接口，platform 为对平台密钥开放的接口（只有平台管理员能取） */
export type OpenApiScope = 'tenant' | 'platform'

/** 租户接口文档的保存文件名 */
export const OPENAPI_FILENAME = 'conduit-openapi.json'

/** 两份文档的地址与保存文件名 */
const OPENAPI: Record<OpenApiScope, { url: string; filename: string }> = {
  tenant: { url: '/api/v1/openapi.json', filename: OPENAPI_FILENAME },
  platform: { url: '/api/v1/openapi.json/platform', filename: 'conduit-platform-openapi.json' },
}

/**
 * 取 OpenAPI 文档（JSON 对象），供「接口文档」页交给 swagger-ui 渲染；经共用的 axios 实例（带当前令牌、401 自动刷新）。
 * 与下载的是同一份按开放清单过滤的文档。失败时抛出 Axios 错误，由调用方按 apiKeyErrorMessage 提示。
 */
export async function fetchOpenApi(scope: OpenApiScope = 'tenant'): Promise<Record<string, unknown>> {
  return (await http.get<Record<string, unknown>>(OPENAPI[scope].url)).data
}

/**
 * 下载 OpenAPI 文档：经共用的 axios 实例以 Blob 取文档（令牌在请求头），租户接口保存为 conduit-openapi.json。
 * 失败时错误 Blob 已解析为 ProblemDetail 后抛出。
 */
export async function downloadOpenApi(scope: OpenApiScope = 'tenant'): Promise<void> {
  const { url, filename } = OPENAPI[scope]
  const file = await fetchFile(url, {}, filename)
  downloadBlob(file.blob, filename)
}
