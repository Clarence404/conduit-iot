/** permissions 单元测试：各身份的权限（平台管理员、代入、租户管理员、只读用户、未登录）与角色、状态、名称的显示 */
import { describe, expect, it } from 'vitest'
import type { UserView } from '@/api/types'
import { builtinRoleName, canManage, canRead, canReadBatch, displayNameOf, permissionsOf, hasPermission, roleLabel, statusLabel } from './permissions'
import { setLocale } from '@/i18n'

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

describe('permissionsOf', () => {
  it('uses scoped permissions instead of the legacy JWT role in enforce mode', () => {
    const scoped=user({ role: 'TENANT_VIEWER', authorizationEnforced: true, permissions: ['device.read', 'device.manage'], tenantPermissions: [] })
    expect(permissionsOf(scoped)).toMatchObject({canWrite: true, canManageUsers: false})
    expect(hasPermission(scoped, 'device.manage')).toBe(true)
    expect(hasPermission(scoped, 'product.manage', true)).toBe(false)
    expect(permissionsOf(user({authorizationEnforced: true, permissions: [], tenantPermissions: []}))).toMatchObject({canWrite: false, canManageUsers: false})
  })
  it('gives the platform admin only the platform', () => {
    expect(permissionsOf(user({ role: 'PLATFORM_ADMIN', tenantCode: null, tenantName: null }))).toEqual({
      isPlatformAdmin: true,
      isImpersonating: false,
      canWrite: false,
      canManageUsers: false,
    })
  })

  it('treats an impersonating platform admin as a tenant admin', () => {
    expect(permissionsOf(user({ impersonatedBy: 'sysadmin' }))).toEqual({
      isPlatformAdmin: false,
      isImpersonating: true,
      canWrite: true,
      canManageUsers: true,
    })
  })

  it('lets tenant admins write and manage users, viewers only read', () => {
    expect(permissionsOf(user({}))).toMatchObject({ canWrite: true, canManageUsers: true, isPlatformAdmin: false })
    expect(permissionsOf(user({ role: 'TENANT_VIEWER' }))).toMatchObject({ canWrite: false, canManageUsers: false })
    expect(permissionsOf(null)).toEqual({ isPlatformAdmin: false, isImpersonating: false, canWrite: false, canManageUsers: false })
  })
})

describe('labels', () => {
  it('names roles, statuses and users in Chinese', () => {
    expect(roleLabel('PLATFORM_ADMIN')).toBe('平台管理员')
    expect(roleLabel('TENANT_ADMIN')).toBe('租户管理员')
    expect(roleLabel('TENANT_VIEWER')).toBe('只读用户')
    expect(statusLabel('ACTIVE')).toBe('启用')
    expect(statusLabel('DISABLED')).toBe('禁用')
    expect(statusLabel('DISABLED', 'tenant')).toBe('停用')
    expect(displayNameOf({ username: 'east-admin', displayName: '华东管理员' })).toBe('华东管理员')
    expect(displayNameOf({ username: 'east-admin', displayName: null })).toBe('east-admin')
    expect(displayNameOf(null)).toBe('')
  })
})

describe('canRead / canManage', () => {
  it('canReadDashboardShadowAndEnforce', () => {
    // shadow：租户管理员与只读用户都能看，未代入的平台管理员与未登录不显示
    expect(canRead(user({}), 'dashboard.read')).toBe(true)
    expect(canRead(user({ role: 'TENANT_VIEWER' }), 'dashboard.read')).toBe(true)
    expect(canRead(user({ role: 'PLATFORM_ADMIN', tenantCode: null, tenantName: null }), 'dashboard.read')).toBe(false)
    expect(canRead(null, 'dashboard.read')).toBe(false)
    // enforce：租户级或项目 / 站点级持有即可
    expect(canRead(user({ authorizationEnforced: true, permissions: ['dashboard.read'], tenantPermissions: [] }), 'dashboard.read')).toBe(true)
    expect(canRead(user({ authorizationEnforced: true, permissions: [], tenantPermissions: ['dashboard.read'] }), 'dashboard.read')).toBe(true)
    expect(canRead(user({ authorizationEnforced: true, permissions: ['device.read'], tenantPermissions: [] }), 'dashboard.read')).toBe(false)
    // canReadBatch 与 canRead 同一规则
    const scoped = user({ authorizationEnforced: true, permissions: ['batch.read'], tenantPermissions: [] })
    expect(canReadBatch(scoped)).toBe(canRead(scoped, 'batch.read'))
  })

  it('canManage follows the manage rule: admins in shadow, permission codes in enforce', () => {
    expect(canManage(user({}), 'dashboard.manage')).toBe(true)
    expect(canManage(user({ role: 'TENANT_VIEWER' }), 'dashboard.manage')).toBe(false)
    expect(canManage(user({ role: 'PLATFORM_ADMIN', tenantCode: null, tenantName: null }), 'dashboard.manage')).toBe(false)
    expect(canManage(user({ authorizationEnforced: true, permissions: ['dashboard.manage'] }), 'dashboard.manage')).toBe(true)
    expect(canManage(user({ authorizationEnforced: true, permissions: ['dashboard.read'] }), 'dashboard.manage')).toBe(false)
  })

  it('labels follow the language after import', () => {
    expect(builtinRoleName({ role_key: 'VIEWER', name: '只读成员', built_in: true })).toBe('只读成员')
    setLocale('en', { persist: false })
    expect(roleLabel('PLATFORM_ADMIN')).toBe('Platform admin')
    expect(statusLabel('DISABLED', 'tenant')).toBe('Disabled')
    expect(builtinRoleName({ role_key: 'VIEWER', name: '只读成员', built_in: true })).toBe('Read-only member')
    expect(builtinRoleName({ role_key: 'CUSTOM_X', name: 'Mine', built_in: false })).toBe('Mine')
  })
})
