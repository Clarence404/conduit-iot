/** auth store 单元测试：登录写入会话、需改密码判断、修改密码与进入/退出租户换用新会话、修改显示名称、恢复失败时清空 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAuthStore } from './auth'
import { authApi } from '@/api/auth'
import { meApi } from '@/api/me'
import { platformApi } from '@/api/platform'
import type { TokenResponse, UserView } from '@/api/types'
import { currentLocale, setLocale } from '@/i18n'

vi.mock('@/api/auth', () => ({ authApi: { login: vi.fn(), refresh: vi.fn(), logout: vi.fn(), exitTenant: vi.fn() } }))
vi.mock('@/api/me', () => ({ meApi: { update: vi.fn(), changePassword: vi.fn() } }))
vi.mock('@/api/platform', () => ({ platformApi: { enter: vi.fn() } }))

function user(patch: Partial<UserView> = {}): UserView {
  return {
    username: 'east-admin',
    displayName: null,
    role: 'TENANT_ADMIN',
    tenantCode: 'east',
    tenantName: '验收租户（华东）',
    mustChangePassword: false,
    impersonatedBy: null,
    ...patch,
  }
}

function session(token: string, patch: Partial<UserView> = {}): TokenResponse {
  return { accessToken: token, expiresIn: 900, user: user(patch) }
}

describe('useAuthStore', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
  })

  it('stores the session on login and flags a required password change', async () => {
    vi.mocked(authApi.login).mockResolvedValue(session('t1', { mustChangePassword: true }))
    const auth = useAuthStore()

    await auth.login('east-admin', 'Init-pass-2026')

    expect(auth.token).toBe('t1')
    expect(auth.needsPasswordChange).toBe(true)
  })

  it('flags a password change reported by an endpoint', () => {
    const auth = useAuthStore()
    auth.setSession(session('t1'))
    expect(auth.needsPasswordChange).toBe(false)

    auth.passwordChangeRequired = true

    expect(auth.needsPasswordChange).toBe(true)
  })

  it('changes the password and swaps in the new session', async () => {
    vi.mocked(meApi.changePassword).mockResolvedValue(session('t2'))
    const auth = useAuthStore()
    auth.setSession(session('t1', { mustChangePassword: true }))
    auth.passwordChangeRequired = true

    await auth.changePassword('Init-pass-2026', 'Active-pass-2026')

    expect(meApi.changePassword).toHaveBeenCalledWith({ oldPassword: 'Init-pass-2026', newPassword: 'Active-pass-2026' })
    expect(auth.token).toBe('t2')
    expect(auth.needsPasswordChange).toBe(false)
  })

  it('enters and exits a tenant', async () => {
    vi.mocked(platformApi.enter).mockResolvedValue(session('imp', { username: 'sysadmin', impersonatedBy: 'sysadmin' }))
    vi.mocked(authApi.exitTenant).mockResolvedValue(
      session('own', { username: 'sysadmin', role: 'PLATFORM_ADMIN', tenantCode: null, tenantName: null }),
    )
    const auth = useAuthStore()

    await auth.enterTenant('east')
    expect(platformApi.enter).toHaveBeenCalledWith('east')
    expect(auth.user?.impersonatedBy).toBe('sysadmin')

    await auth.exitTenant()
    expect(auth.token).toBe('own')
    expect(auth.user?.role).toBe('PLATFORM_ADMIN')
  })

  it('updates the display name from the server response', async () => {
    vi.mocked(meApi.update).mockResolvedValue(user({ displayName: '华东运维 张工' }))
    const auth = useAuthStore()
    auth.setSession(session('t1'))

    await auth.updateProfile('华东运维 张工')

    expect(meApi.update).toHaveBeenCalledWith({ displayName: '华东运维 张工' })
    expect(auth.user?.displayName).toBe('华东运维 张工')
  })

  it('clears everything when the cookie cannot restore the session', async () => {
    vi.mocked(authApi.refresh).mockRejectedValue(new Error('401'))
    const auth = useAuthStore()
    auth.setSession(session('t1'))
    auth.passwordChangeRequired = true

    expect(await auth.restore()).toBe(false)
    expect(auth.token).toBeNull()
    expect(auth.user).toBeNull()
    expect(auth.passwordChangeRequired).toBe(false)
  })

  it('bumps the session generation on every new session and on clear', () => {
    const auth = useAuthStore()
    const g0 = auth.generation

    auth.setSession(session('t1'))
    const g1 = auth.generation
    auth.clear()

    expect(g1).toBeGreaterThan(g0)
    expect(auth.generation).toBeGreaterThan(g1)
  })

  it('accountLocaleWins', async () => {
    setLocale('zh-CN', { persist: false })
    vi.mocked(authApi.login).mockResolvedValue(session('t1', { locale: 'en' }))

    await useAuthStore().login('east-admin', 'Init-pass-2026')

    expect(currentLocale()).toBe('en')
  })

  it('nullAccountLocaleKeepsLocal', async () => {
    setLocale('en', { persist: false })
    vi.mocked(authApi.refresh).mockResolvedValue(session('t1', { locale: null }))

    vi.mocked(meApi.update).mockResolvedValue(user({ locale: 'en' }))
    const auth = useAuthStore()
    // 共用浏览器：本机的英文可能是上一个人的，不得存进这个账号
    expect(await auth.restore()).toBe(true)
    expect(meApi.update).not.toHaveBeenCalled()
    auth.chosenLocale = 'en'
    expect(await auth.restore()).toBe(true)
    await Promise.resolve()

    expect(currentLocale()).toBe('en')
    // 本人在登录页选过：存到账号，只存一次
    expect(auth.chosenLocale).toBeNull()
    expect(meApi.update).toHaveBeenCalledWith({ locale: 'en' })
    expect(auth.user?.locale).toBe('en')
  })

  it('does not save the default language nor before a required password change', async () => {
    setLocale('zh-CN', { persist: false })
    useAuthStore().setSession(session('t1', { locale: null }))
    setLocale('en', { persist: false })
    useAuthStore().chosenLocale = 'en'
    useAuthStore().setSession(session('t2', { locale: null, mustChangePassword: true }))
    expect(meApi.update).not.toHaveBeenCalled()
    setLocale('zh-CN', { persist: false })
  })
})
