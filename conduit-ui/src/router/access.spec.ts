/** accessRedirect 单元测试：平台管理员访问租户页面带到租户管理；租户身份访问平台页面带到首页；只读用户不能进入用户管理；其余放行 */
import { describe, expect, it } from 'vitest'
import type { UserView } from '@/api/types'
import { ROUTE_META } from './meta'
import { accessRedirect } from './access'
import { t } from '@/i18n'

function user(patch: Partial<UserView>): UserView {
  return {
    username: 'u',
    displayName: null,
    role: 'TENANT_ADMIN',
    tenantCode: 'east',
    tenantName: '验收租户（华东）',
    mustChangePassword: false,
    impersonatedBy: null,
    ...patch,
  }
}

const platform = user({ role: 'PLATFORM_ADMIN', tenantCode: null, tenantName: null })
const admin = user({})
const viewer = user({ role: 'TENANT_VIEWER' })
const impersonating = user({ impersonatedBy: 'sysadmin' })

describe('accessRedirect', () => {
  it('keeps users without batch.read out of the batch job pages', () => {
    const none = user({ authorizationEnforced: true, permissions: ['device.read'], tenantPermissions: [] })
    expect(accessRedirect({ meta: ROUTE_META['batch-jobs'] }, none)).toEqual({ name: 'home' })
    expect(accessRedirect({ meta: ROUTE_META['batch-job-detail'] }, none)).toEqual({ name: 'home' })
    expect(accessRedirect({ meta: ROUTE_META['batch-jobs'] }, user({ authorizationEnforced: true, permissions: ['batch.read'] }))).toBeNull()
    expect(accessRedirect({ meta: ROUTE_META['batch-jobs'] }, viewer)).toBeNull()
    expect(accessRedirect({ meta: ROUTE_META['batch-jobs'] }, admin)).toBeNull()
  })

  it('sends the platform admin from tenant pages to the tenant list', () => {
    expect(accessRedirect({ meta: ROUTE_META.products }, platform)).toEqual({ name: 'tenants' })
    expect(accessRedirect({ meta: ROUTE_META['device-detail'] }, platform)).toEqual({ name: 'tenants' })
    expect(accessRedirect({ meta: ROUTE_META.users }, platform)).toEqual({ name: 'tenants' })
    expect(accessRedirect({ meta: ROUTE_META.tenants }, platform)).toBeNull()
    expect(accessRedirect({ meta: ROUTE_META['platform-api-keys'] }, platform)).toBeNull()
    expect(accessRedirect({ meta: ROUTE_META.home }, platform)).toBeNull()
  })

  it('sends tenant identities from platform pages to home', () => {
    expect(accessRedirect({ meta: ROUTE_META.tenants }, admin)).toEqual({ name: 'home' })
    expect(accessRedirect({ meta: ROUTE_META.tenants }, viewer)).toEqual({ name: 'home' })
    expect(accessRedirect({ meta: ROUTE_META.tenants }, impersonating)).toEqual({ name: 'home' })
  })

  it('keeps user management for those who may manage users', () => {
    expect(accessRedirect({ meta: ROUTE_META.users }, admin)).toBeNull()
    expect(accessRedirect({ meta: ROUTE_META.users }, impersonating)).toBeNull()
    expect(accessRedirect({ meta: ROUTE_META.users }, viewer)).toEqual({ name: 'home' })
    expect(accessRedirect({ meta: ROUTE_META.products }, viewer)).toBeNull()
  })

  it('requires alarm.read for the alarm pages', () => {
    expect(accessRedirect({ meta: ROUTE_META.alarms }, user({ authorizationEnforced: true, permissions: [], tenantPermissions: [] }))).toEqual({ name: 'home' })
    expect(accessRedirect({ meta: ROUTE_META.alarms }, user({ authorizationEnforced: true, permissions: ['alarm.read'] }))).toBeNull()
    expect(accessRedirect({ meta: ROUTE_META['alarm-detail'] }, viewer)).toBeNull()
  })

  it('dashboardRouteRedirectsWithoutRead', () => {
    const meta = { scope: 'tenant', requires: 'dashboardRead' } as const
    expect(accessRedirect({ meta }, user({ authorizationEnforced: true, permissions: ['device.read'], tenantPermissions: [] }))).toEqual({ name: 'home' })
    expect(accessRedirect({ meta }, user({ authorizationEnforced: true, permissions: ['dashboard.read'] }))).toBeNull()
    expect(accessRedirect({ meta }, viewer)).toBeNull()
    expect(accessRedirect({ meta }, platform)).toEqual({ name: 'tenants' })
  })

  it('assetsRouteRedirectsWithoutRead', () => {
    const meta = { scope: 'tenant', requires: 'assetRead' } as const
    expect(accessRedirect({ meta }, user({ authorizationEnforced: true, permissions: ['device.read'], tenantPermissions: [] }))).toEqual({ name: 'home' })
    expect(accessRedirect({ meta }, user({ authorizationEnforced: true, permissions: [], tenantPermissions: ['asset.read'] }))).toBeNull()
    expect(accessRedirect({ meta }, admin)).toBeNull()
  })
  it('reportRouteRedirectsWithoutRead (V0.6-C)', () => {
    expect(accessRedirect({ meta: ROUTE_META.reports }, user({ authorizationEnforced: true, permissions: ['device.read'], tenantPermissions: [] }))).toEqual({ name: 'home' })
    expect(accessRedirect({ meta: ROUTE_META['report-detail'] }, user({ authorizationEnforced: true, permissions: ['dashboard.read'], tenantPermissions: [] }))).toEqual({ name: 'home' })
    expect(accessRedirect({ meta: ROUTE_META.reports }, user({ authorizationEnforced: true, permissions: ['report.read'] }))).toBeNull()
    expect(accessRedirect({ meta: ROUTE_META['report-detail'] }, viewer)).toBeNull()
    expect(accessRedirect({ meta: ROUTE_META.reports }, platform)).toEqual({ name: 'tenants' })
  })
  it('apiKeysRoute: impersonation goes home, platform admin goes to tenant management, viewers may enter (V0.7-A)', () => {
    expect(accessRedirect({ meta: ROUTE_META['api-keys'] }, impersonating)).toEqual({ name: 'home' })
    expect(accessRedirect({ meta: ROUTE_META['api-keys'] }, platform)).toEqual({ name: 'tenants' })
    expect(accessRedirect({ meta: ROUTE_META['api-keys'] }, viewer)).toBeNull()
    expect(accessRedirect({ meta: ROUTE_META['api-keys'] }, admin)).toBeNull()
    expect(accessRedirect({ meta: ROUTE_META['api-keys'] }, user({ authorizationEnforced: true, permissions: [], tenantPermissions: [] }))).toBeNull()
  })

  it('accessCenterRoute: everyone signed in may enter, including the platform admin and impersonation (V0.7-A 接入中心)', () => {
    for (const u of [platform, admin, viewer, impersonating, user({ authorizationEnforced: true, permissions: [], tenantPermissions: [] })]) {
      expect(accessRedirect({ meta: ROUTE_META.access }, u)).toBeNull()
    }
    expect(t(ROUTE_META.access.title)).toBe('接入中心')
    expect(ROUTE_META.access.menu).toBe('/access')
    expect(ROUTE_META.access.breadcrumb.map((b) => t(b.label))).toEqual(['开放集成', '接入中心'])
    expect('api-docs' in ROUTE_META).toBe(false)
  })

  it('names the platform tenant page 租户管理 (V0.7-A)', () => {
    expect(t(ROUTE_META.tenants.title)).toBe('租户管理')
    expect(t(ROUTE_META.tenants.breadcrumb.at(-1)!.label)).toBe('租户管理')
    expect(t(ROUTE_META['api-keys'].title)).toBe('API 密钥')
    expect(ROUTE_META['api-keys'].breadcrumb.map((b) => t(b.label))).toEqual(['开放集成', 'API 密钥'])
  })
})
