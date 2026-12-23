import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import RoleManagementDialog from './RoleManagementDialog.vue'
import { authorizationApi } from '@/api/authorization'
import { settle } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'

vi.mock('@/api/authorization', () => ({ authorizationApi: {
  roles: vi.fn(), permissionCatalog: vi.fn(), createRole: vi.fn(), updateRole: vi.fn(), deleteRole: vi.fn(),
} }))
type Vm = { ready: boolean; form: { roleKey: string; name: string; scopeMask: string; status: string; permissions: string[] }; create(): void; save(): Promise<void> }
describe('RoleManagementDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(authorizationApi.roles).mockResolvedValue([])
    vi.mocked(authorizationApi.permissionCatalog).mockResolvedValue(['device.read'])
    vi.mocked(authorizationApi.createRole).mockResolvedValue({} as Awaited<ReturnType<typeof authorizationApi.createRole>>)
  })
  it('creates a custom role only after loading the permission catalog', async () => {
    const wrapper = mount(RoleManagementDialog, { props: { modelValue: true }, global: { plugins: [ElementPlus] }, attachTo: document.body })
    const vm = wrapper.vm as unknown as Vm
    await settle()
    expect(vm.ready).toBe(true)
    vm.create()
    vm.form = { roleKey: 'CUSTOM_INSPECTOR', name: '巡检', scopeMask: 'PROJECT', status: 'ACTIVE', permissions: ['device.read'] }
    await vm.save()
    expect(authorizationApi.createRole).toHaveBeenCalledWith(vm.form)
    wrapper.unmount()
  })

  it('renders in English with translated built-in role names', async () => {
    document.body.innerHTML = ''
    setLocale('en', { persist: false })
    vi.mocked(authorizationApi.roles).mockResolvedValue([
      { role_key: 'TENANT_OWNER', name: '租户所有者', scope_mask: 'TENANT', status: 'ACTIVE', built_in: true, permissions: ['device.read'] },
    ])
    const wrapper = mount(RoleManagementDialog, { props: { modelValue: true }, global: { plugins: [ElementPlus] }, attachTo: document.body })
    await settle()
    const text = document.body.textContent ?? ''
    expect(text).toContain('Role management')
    expect(text).toContain('Tenant owner')
    expect(text).toContain('Built-in')
    expect(text).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
    wrapper.unmount()
  })
})
