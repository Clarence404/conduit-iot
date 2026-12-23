/**
 * DashboardListView 组件测试（V0.6-A spec 5.4～5.6）：空列表引导新建（只给有 dashboard.manage 的身份）、新建后进入编辑、
 * 复制 / 删除按行级 permissions 显示（shadow 模式按角色）、范围与组件数显示、按名称搜索。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import DashboardListView from './DashboardListView.vue'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'
import { dashboardApi, type DashboardView as Board } from '@/api/dashboards'
import { organizationApi } from '@/api/organization'
import type { UserView } from '@/api/types'
import { invalidateOrgTree } from '@/utils/orgScope'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'

vi.mock('@/api/dashboards', () => ({ dashboardApi: { list: vi.fn(), create: vi.fn(), copy: vi.fn(), remove: vi.fn() } }))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') } }
})
vi.mock('@/api/organization', () => ({
  organizationApi: { tree: vi.fn() },
  projectApi: { list: vi.fn() },
  siteApi: { list: vi.fn() },
  assetApi: { list: vi.fn() },
}))

function row(id: number, permissions: string[] | null): Board {
  return {
    id, name: `看板-${id}`, description: null, scope: id === 1 ? { type: 'TENANT', code: null, name: null } : { type: 'SITE', code: 's1', name: '东区' },
    widgetCount: 5, version: 1, createdByName: 'admin', updatedByName: '张三', createdAt: '', updatedAt: '2026-12-15T10:00:00Z',
    permissions, layout: null,
  }
}

const mounted: VueWrapper[] = []

async function mountList(user: Partial<UserView> = {}) {
  const router = createTestRouter()
  await router.push('/dashboards')
  await router.isReady()
  const wrapper = mount(DashboardListView, {
    global: { plugins: [createTestPinia(user), router, ElementPlus] },
    attachTo: document.body,
  })
  mounted.push(wrapper)
  await settle()
  return { wrapper, router }
}

/** 第 n 行（从 0 起）的操作按钮 data-test 集合 */
function actions(wrapper: VueWrapper, n: number): string[] {
  const tr = wrapper.findAll('.el-table__body tr')[n]
  return tr.findAll('[data-test]').map((b) => b.attributes('data-test')!).filter((t) => ['open', 'copy', 'delete'].includes(t))
}

describe('DashboardListView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    invalidateOrgTree()
    vi.mocked(organizationApi.tree).mockResolvedValue({ nodes: [], nodeCount: 0 })
    vi.mocked(dashboardApi.list).mockResolvedValue({ items: [row(1, null), row(2, null)], total: 2, page: 1, size: 10 })
  })

  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
  })

  it('lists dashboards with scope, widget count and updater, 10 per page', async () => {
    const { wrapper } = await mountList()
    expect(dashboardApi.list).toHaveBeenCalledWith({ keyword: undefined, page: 1, size: 10 })
    const text = wrapper.find('.el-table__body').text()
    expect(text).toContain('看板-1')
    expect(text).toContain('全租户')
    expect(text).toContain('站点：东区')
    expect(text).toContain('张三')
  })

  it('emptyStateGuidesCreate', async () => {
    vi.mocked(dashboardApi.list).mockResolvedValue({ items: [], total: 0, page: 1, size: 10 })
    const { wrapper, router } = await mountList()
    const empty = wrapper.find('.el-empty')
    expect(empty.text()).toContain('还没有仪表盘')
    await empty.find('[data-test="empty-create"]').trigger('click')
    await settle()
    expect(document.body.textContent).toContain('新建仪表盘')

    vi.mocked(dashboardApi.create).mockResolvedValue({ ...row(9, null), layout: { widgets: [] } })
    const vm = wrapper.vm as unknown as { form: { name: string }; submitCreate(): Promise<void> }
    vm.form.name = '新看板'
    await vm.submitCreate()
    await settle()
    expect(dashboardApi.create).toHaveBeenCalledWith({ name: '新看板', description: null, scope: { type: 'TENANT' } })
    expect(router.currentRoute.value.name).toBe('dashboard-view')
    expect(router.currentRoute.value.params.id).toBe('9')
    expect(router.currentRoute.value.query.edit).toBe('1')
  })

  it('offers 全租户 in the create dialog only with tenant-level dashboard.manage', async () => {
    vi.mocked(dashboardApi.list).mockResolvedValue({ items: [], total: 0, page: 1, size: 10 })
    const open = async (user: Partial<UserView>) => {
      const { wrapper } = await mountList(user)
      await wrapper.find('[data-test="create"]').trigger('click')
      await settle()
      return wrapper
    }
    type Vm = { form: { name: string; scope: unknown }; submitCreate(): Promise<void> }

    // shadow 模式的租户管理员：可选全租户，缺省全租户
    let w = await open({})
    expect(w.findComponent(OrgTreeSelect).props('allowTenant')).toBe(true)
    expect((w.vm as unknown as Vm).form.scope).toEqual({ type: 'TENANT' })
    w.unmount()

    // enforce 下租户级持有
    w = await open({ authorizationEnforced: true, permissions: ['dashboard.manage'], tenantPermissions: ['dashboard.manage'] })
    expect(w.findComponent(OrgTreeSelect).props('allowTenant')).toBe(true)
    w.unmount()

    // enforce 下只在项目 / 站点持有：不给全租户，缺省不选，不选不能提交
    w = await open({ authorizationEnforced: true, permissions: ['dashboard.read', 'dashboard.manage'], tenantPermissions: [] })
    expect(w.findComponent(OrgTreeSelect).props('allowTenant')).toBe(false)
    const vm = w.vm as unknown as Vm
    expect(vm.form.scope).toBeNull()
    vm.form.name = '项目看板'
    await vm.submitCreate()
    await settle()
    expect(dashboardApi.create).not.toHaveBeenCalled()
    expect(document.body.textContent).toContain('请选择项目或站点')
    w.unmount()
  })

  it('does not offer create to read-only identities', async () => {
    vi.mocked(dashboardApi.list).mockResolvedValue({ items: [], total: 0, page: 1, size: 10 })
    const { wrapper } = await mountList({ role: 'TENANT_VIEWER' })
    expect(wrapper.find('[data-test="empty-create"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="create"]').exists()).toBe(false)
  })

  it('actionsFollowRowPermissions', async () => {
    vi.mocked(dashboardApi.list).mockResolvedValue({
      items: [row(1, ['dashboard.read', 'dashboard.manage']), row(2, ['dashboard.read'])], total: 2, page: 1, size: 10,
    })
    const { wrapper } = await mountList({ authorizationEnforced: true, permissions: ['dashboard.read', 'dashboard.manage'], tenantPermissions: [] })
    expect(actions(wrapper, 0)).toEqual(['open', 'copy', 'delete'])
    expect(actions(wrapper, 1)).toEqual(['open'])

    // shadow 模式（permissions 为 null）按角色：只读用户只能打开
    vi.mocked(dashboardApi.list).mockResolvedValue({ items: [row(1, null)], total: 1, page: 1, size: 10 })
    const viewer = await mountList({ role: 'TENANT_VIEWER' })
    expect(actions(viewer.wrapper, 0)).toEqual(['open'])
    const admin = await mountList()
    expect(actions(admin.wrapper, 0)).toEqual(['open', 'copy', 'delete'])
  })

  it('opens screen mode for every reader, including read-only users', async () => {
    const { wrapper, router } = await mountList({ role: 'TENANT_VIEWER' })
    await wrapper.findAll('.el-table__body tr')[1].find('[data-test="screen"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.name).toBe('dashboard-screen')
    expect(router.currentRoute.value.params.id).toBe('2')
  })

  it('deletes after confirmation and reloads', async () => {
    vi.mocked(dashboardApi.remove).mockResolvedValue(undefined)
    const { wrapper } = await mountList()
    await wrapper.findAll('.el-table__body tr')[0].find('[data-test="delete"]').trigger('click')
    await settle()
    expect(dashboardApi.remove).toHaveBeenCalledWith(1)
    expect(dashboardApi.list).toHaveBeenCalledTimes(2)
  })

  it('renders the list and the create dialog in English', async () => {
    document.body.innerHTML = ''
    setLocale('en', { persist: false })
    vi.mocked(dashboardApi.list).mockResolvedValue({ items: [{ ...row(1, null), name: 'Plant', updatedByName: 'admin' }, { ...row(2, null), name: 'East', updatedByName: 'admin', scope: { type: 'SITE', code: 's1', name: 'East site' } }], total: 2, page: 1, size: 10 })
    const { wrapper } = await mountList()
    expect(wrapper.find('.page-header').text()).toContain('Dashboards')
    expect(wrapper.text()).toContain('Entire tenant')
    expect(wrapper.text()).toContain('Site: East site')
    expect(wrapper.text()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
    await wrapper.find('[data-test="create"]').trigger('click')
    await settle()
    expect(document.body.textContent).toContain('New dashboard')
    expect(document.body.textContent).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
  })
})
