/**
 * 平台管理员的 REST 调用（/api/v1/platform/**）：平台概况；租户的列表、新建、改名、停用/启用、删除；某租户的用户；
 * 重置租户管理员密码；进入租户（返回代入令牌，由 stores/auth 写入会话）。租户编码与用户名经 encodeURIComponent 拼进路径。
 */

import { http } from './client'
import type { Uplink } from './overview'
import type {
  CreateTenantRequest,
  PageView,
  PlatformOverview,
  TenantQuery,
  TenantUserView,
  TenantView,
  TokenResponse,
  UpdateTenantRequest,
} from './types'

const tenantPath = (code: string) => `/api/v1/platform/tenants/${encodeURIComponent(code)}`

/** 平台首页状态（最多约一分钟前的数据）；某一项读不到时为 null，不用 0 代替 */
export interface PlatformStatus {
  totals: {
    tenants: number
    activeTenants: number
    devices: number
    enabledDevices: number
    online: number | null
    ingestTps: number | null
    peakTps: number | null
  }
  health: { streams: number | null; runningStreams: number | null; lagMs: number | null; rollupPending: number; failingPushes: number }
  attention: { code: string; name: string; reason: 'CRITICAL_ALARMS' | 'DEVICES_OFFLINE' | 'NO_DEVICES'; count: number }[]
  tenants: {
    code: string
    name: string
    active: boolean
    deviceCount: number
    enabledCount: number
    onlineCount: number | null
    uplinkToday: number | null
    activeAlarms: number
    criticalAlarms: number
  }[]
  uplink: Uplink | null
  deadLastHour: number | null
}

export const platformApi = {
  status: () => http.get<PlatformStatus>('/api/v1/platform/overview/status').then((r) => r.data),
  overview: () => http.get<PlatformOverview>('/api/v1/platform/overview').then((r) => r.data),
  listTenants: (query: TenantQuery) =>
    http.get<PageView<TenantView>>('/api/v1/platform/tenants', { params: query }).then((r) => r.data),
  createTenant: (req: CreateTenantRequest) =>
    http.post<TenantView>('/api/v1/platform/tenants', req).then((r) => r.data),
  updateTenant: (code: string, req: UpdateTenantRequest) =>
    http.put<TenantView>(tenantPath(code), req).then((r) => r.data),
  disableTenant: (code: string) => http.post<TenantView>(`${tenantPath(code)}/disable`).then((r) => r.data),
  enableTenant: (code: string) => http.post<TenantView>(`${tenantPath(code)}/enable`).then((r) => r.data),
  removeTenant: (code: string) => http.delete(tenantPath(code)).then(() => undefined),
  tenantUsers: (code: string) => http.get<TenantUserView[]>(`${tenantPath(code)}/users`).then((r) => r.data),
  resetAdminPassword: (code: string, username: string, password: string) =>
    http
      .post(`${tenantPath(code)}/users/${encodeURIComponent(username)}/reset-password`, { password })
      .then(() => undefined),
  enter: (code: string) => http.post<TokenResponse>(`${tenantPath(code)}/enter`).then((r) => r.data),
}
