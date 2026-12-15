/**
 * orgScope 单元测试：组织引用转接口范围参数（全租户不带参数、资产带 includeDescendants）、键的互转与仪表盘范围请求，
 * 以及组织树缓存随会话身份切换失效（自动刷新 token 不失效）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { dashboardScopeInput, invalidateOrgTree, loadOrgTree, orgRefKey, parseOrgRefKey, scopeParams } from './orgScope'
import { organizationApi } from '@/api/organization'
import { authApi } from '@/api/auth'
import { platformApi } from '@/api/platform'
import { useAuthStore } from '@/stores/auth'
import type { TokenResponse, UserView } from '@/api/types'

vi.mock('@/api/organization', () => ({ organizationApi: { tree: vi.fn() } }))
vi.mock('@/api/auth', () => ({ authApi: { login: vi.fn(), refresh: vi.fn(), logout: vi.fn(), exitTenant: vi.fn() } }))
vi.mock('@/api/platform', () => ({ platformApi: { enter: vi.fn() } }))

describe('scopeParams', () => {
  it('tenantRefGivesNoParams', () => {
    expect(scopeParams(null)).toEqual({})
    expect(scopeParams({ type: 'TENANT' })).toEqual({})
  })

  it('assetRefCarriesIncludeDescendants', () => {
    expect(scopeParams({ type: 'ASSET', code: 'a1' })).toEqual({ assetCode: 'a1', includeDescendants: true })
    expect(scopeParams({ type: 'ASSET', code: 'a1' }, false)).toEqual({ assetCode: 'a1', includeDescendants: false })
    // includeDescendants 只对资产有意义，项目与站点不带
    expect(scopeParams({ type: 'PROJECT', code: 'p1' }, false)).toEqual({ projectCode: 'p1' })
    expect(scopeParams({ type: 'SITE', code: 's1' })).toEqual({ siteCode: 's1' })
  })
})

describe('orgRefKey', () => {
  it('round-trips refs through string keys', () => {
    expect(orgRefKey({ type: 'TENANT' })).toBe('TENANT')
    expect(orgRefKey({ type: 'SITE', code: 'demo:site' })).toBe('SITE:demo:site')
    expect(parseOrgRefKey('SITE:demo:site')).toEqual({ type: 'SITE', code: 'demo:site' })
    expect(parseOrgRefKey('TENANT')).toEqual({ type: 'TENANT' })
    expect(parseOrgRefKey('')).toBeNull()
    expect(parseOrgRefKey('BOGUS:x')).toBeNull()
  })
})

describe('dashboardScopeInput', () => {
  it('maps refs to explicit dashboard scopes', () => {
    expect(dashboardScopeInput(null)).toEqual({ type: 'TENANT' })
    expect(dashboardScopeInput({ type: 'TENANT' })).toEqual({ type: 'TENANT' })
    expect(dashboardScopeInput({ type: 'PROJECT', code: 'p1' })).toEqual({ type: 'PROJECT', projectCode: 'p1' })
    expect(dashboardScopeInput({ type: 'SITE', code: 's1' })).toEqual({ type: 'SITE', siteCode: 's1' })
    expect(() => dashboardScopeInput({ type: 'ASSET', code: 'a1' })).toThrow()
  })
})

describe('loadOrgTree cache', () => {
  function user(patch: Partial<UserView> = {}): UserView {
    return { username: 'east-admin', displayName: null, role: 'TENANT_ADMIN', tenantCode: 'east', tenantName: '华东', mustChangePassword: false, impersonatedBy: null, ...patch }
  }
  function session(patch: Partial<UserView> = {}): TokenResponse {
    return { accessToken: 't', expiresIn: 900, user: user(patch) }
  }

  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    invalidateOrgTree()
    vi.mocked(organizationApi.tree).mockResolvedValue({ nodes: [], nodeCount: 0 })
  })

  it('keeps the tree across a token refresh with the same identity', async () => {
    const auth = useAuthStore()
    auth.token = 'a'
    auth.user = user()
    await loadOrgTree()
    await loadOrgTree()
    // 自动刷新：换 token、用响应里的用户（同一身份的新对象）更新会话，不清缓存
    auth.token = 'b'
    auth.user = user()
    await loadOrgTree()
    expect(organizationApi.tree).toHaveBeenCalledTimes(1)
  })

  it('refetches when the session identity changes', async () => {
    const auth = useAuthStore()
    auth.user = user()
    await loadOrgTree()
    // 换租户（不经 store 动作，例如刷新时代入的租户已停用而退回）：按身份键失效
    auth.user = user({ username: 'west-admin', tenantCode: 'west' })
    await loadOrgTree()
    expect(organizationApi.tree).toHaveBeenCalledTimes(2)
    auth.user = user({ username: 'west-admin', tenantCode: 'west', impersonatedBy: 'sysadmin' })
    await loadOrgTree()
    expect(organizationApi.tree).toHaveBeenCalledTimes(3)
  })

  it('is invalidated by login, enter / exit tenant and logout in the auth store', async () => {
    const auth = useAuthStore()
    vi.mocked(authApi.login).mockResolvedValue(session())
    vi.mocked(platformApi.enter).mockResolvedValue(session())
    vi.mocked(authApi.exitTenant).mockResolvedValue(session())
    vi.mocked(authApi.logout).mockResolvedValue(undefined as never)
    auth.user = user()
    await loadOrgTree()
    // 每次动作后身份键相同，只有显式清除才会重新请求
    await auth.login('east-admin', 'x')
    await loadOrgTree()
    await auth.enterTenant('east')
    await loadOrgTree()
    await auth.exitTenant()
    await loadOrgTree()
    expect(organizationApi.tree).toHaveBeenCalledTimes(4)
    await auth.logout()
    await loadOrgTree()
    await loadOrgTree()
    expect(organizationApi.tree).toHaveBeenCalledTimes(5)
  })
})
