/**
 * DashboardView 组件测试（V0.6-A spec 5.5、5.6）：query 覆盖时间范围与刷新间隔（不保存，改设置后同步到 query）、
 * 单个组件失败只影响该组件（「加载失败，重试」）、只读身份隐藏编辑 / 复制 / 删除、不存在或无权时显示空状态；
 * 编辑模式（?edit=1）：保存带进入编辑时的版本与看板范围、409 时提供「重新加载」与「另存为副本」、有未保存修改时离开要确认。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import { AxiosError } from 'axios'
import DashboardView from './DashboardView.vue'
import GridEditor from '@/components/dashboard/GridEditor.vue'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'
import { dashboardApi, type DashboardView as Board, type DashboardWidget } from '@/api/dashboards'
import { telemetryApi } from '@/api/telemetry'
import { historyApi } from '@/api/history'
import { deviceStatsApi } from '@/api/deviceStats'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'

vi.mock('@/utils/echarts', () => ({
  chartLocale: () => 'ZH',
  echarts: { init: vi.fn(() => ({ setOption: vi.fn(), dispose: vi.fn(), resize: vi.fn() })) },
}))
vi.mock('@/api/dashboards', () => ({ dashboardApi: { get: vi.fn(), update: vi.fn(), copy: vi.fn(), remove: vi.fn(), create: vi.fn() } }))
vi.mock('@/api/telemetry', () => ({ telemetryApi: { latestBatch: vi.fn() } }))
vi.mock('@/api/history', () => ({ historyApi: { query: vi.fn() } }))
vi.mock('@/api/deviceStats', () => ({ deviceStatsApi: { get: vi.fn() } }))
vi.mock('@/api/devices', () => ({ deviceApi: { list: vi.fn() } }))
vi.mock('@/api/alarms', () => ({ listAlarms: vi.fn() }))
vi.mock('@/api/organization', () => ({ organizationApi: { tree: vi.fn().mockResolvedValue({ nodes: [] }) } }))

const WIDGETS: DashboardWidget[] = [
  { id: 'v1', type: 'VALUE', title: '功率', x: 0, y: 0, w: 6, h: 4, config: { deviceKey: 'dk1', property: 'pac' } },
  { id: 's1', type: 'DEVICE_STATUS', title: '设备状态', x: 6, y: 0, w: 6, h: 4, config: { scope: { type: 'TENANT' } } },
  { id: 'l1', type: 'LINE', title: '曲线', x: 0, y: 4, w: 12, h: 6, config: { series: [{ deviceKey: 'dk1', property: 'pac' }] } },
]

function board(permissions: string[] | null = null): Board {
  return {
    id: 1, name: '电站总览', description: '西北电站', scope: { type: 'SITE', code: 'demo-site-1', name: '西北光伏东区' }, widgetCount: 3,
    version: 4, createdByName: 'admin', updatedByName: 'admin', createdAt: '', updatedAt: '', permissions,
    layout: { schema: 1, settings: { timeRange: { preset: '24h' }, refresh: '30s' }, widgets: WIDGETS },
  }
}

function httpError(status: number, code: string) {
  return new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
    status, data: { code, detail: '失败' }, statusText: '', headers: {}, config: {} as never,
  } as never)
}

const mounted: VueWrapper[] = []

async function mountView(url = '/dashboards/1', user: Partial<UserView> = {}) {
  const router = createTestRouter()
  await router.push(url)
  await router.isReady()
  const wrapper = mount(DashboardView, {
    props: { id: String(router.currentRoute.value.params.id) },
    global: { plugins: [createTestPinia(user), router, ElementPlus] },
    attachTo: document.body,
  })
  mounted.push(wrapper)
  await settle()
  return { wrapper, router }
}

describe('DashboardView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(dashboardApi.get).mockResolvedValue(board())
    vi.mocked(telemetryApi.latestBatch).mockResolvedValue({
      items: [{ deviceKey: 'dk1', deviceName: '一号', online: true, values: [{ identifier: 'pac', name: '功率', value: 41.37, ts: 1, unit: 'kW', decimals: 2, type: 'DOUBLE', enumLabel: null }] }],
      missing: [],
    })
    vi.mocked(historyApi.query).mockImplementation(async (deviceKey, props, from, to) => ({ deviceKey, from, to, bucketMs: null, series: [] }))
    vi.mocked(deviceStatsApi.get).mockResolvedValue({ total: 3, enabled: 3, disabled: 0, retired: 0, online: 2, offline: 1 })
  })

  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
  })

  it('renders the header and every widget', async () => {
    const { wrapper } = await mountView()
    expect(dashboardApi.get).toHaveBeenCalledWith(1)
    expect(wrapper.find('[data-test="board-name"]').text()).toBe('电站总览')
    expect(wrapper.find('[data-test="board-scope"]').text()).toContain('西北光伏东区')
    expect(wrapper.findAll('[data-test="widget-cell"]')).toHaveLength(3)
    expect(wrapper.find('[data-test="value"]').text()).toBe('41.37')
  })

  it('queryOverridesNotSavedAndSynced', async () => {
    const { wrapper, router } = await mountView('/dashboards/1?range=1h&refresh=off')
    const vm = wrapper.vm as unknown as { rangeKey: string; refresh: string; applyRange(k: string): void; applyRefresh(r: string): void }
    expect(vm.rangeKey).toBe('1h')
    expect(vm.refresh).toBe('off')
    const [, , from, to] = vi.mocked(historyApi.query).mock.calls[0]
    expect(to - from).toBe(3_600_000)

    vm.applyRefresh('10s')
    await settle()
    expect(router.currentRoute.value.query).toMatchObject({ range: '1h', refresh: '10s' })
    vm.applyRange('7d')
    await settle()
    expect(router.currentRoute.value.query).toMatchObject({ range: '7d', refresh: '10s' })
    expect(vm.rangeKey).toBe('7d')
    expect(dashboardApi.update).not.toHaveBeenCalled()
  })

  it('ignores an invalid query override and uses the board setting', async () => {
    const { wrapper } = await mountView('/dashboards/1?range=99d&refresh=7s')
    const vm = wrapper.vm as unknown as { rangeKey: string; refresh: string }
    expect(vm.rangeKey).toBe('24h')
    expect(vm.refresh).toBe('30s')
  })

  it('singleWidgetFailureIsolated', async () => {
    vi.mocked(deviceStatsApi.get).mockRejectedValue(httpError(500, 'X'))
    const { wrapper } = await mountView()
    const cells = wrapper.findAll('[data-test="widget-cell"]')
    expect(cells[1].text()).toContain('加载失败，重试')
    expect(cells[0].text()).not.toContain('加载失败')
    expect(cells[0].find('[data-test="value"]').text()).toBe('41.37')

    vi.mocked(deviceStatsApi.get).mockResolvedValue({ total: 3, enabled: 3, disabled: 0, retired: 0, online: 2, offline: 1 })
    await cells[1].find('[data-test="widget-retry"]').trigger('click')
    await settle()
    expect(wrapper.findAll('[data-test="widget-cell"]')[1].text()).not.toContain('加载失败')
  })

  it('readOnlyHidesEditCopyDelete', async () => {
    const viewer = await mountView('/dashboards/1', { role: 'TENANT_VIEWER' })
    for (const t of ['edit', 'copy', 'delete']) expect(viewer.wrapper.find(`[data-test="${t}"]`).exists()).toBe(false)

    vi.mocked(dashboardApi.get).mockResolvedValue(board(['dashboard.read']))
    const enforcedViewer = await mountView('/dashboards/1', { authorizationEnforced: true, permissions: ['dashboard.read'], tenantPermissions: [] })
    for (const t of ['edit', 'copy', 'delete']) expect(enforcedViewer.wrapper.find(`[data-test="${t}"]`).exists()).toBe(false)

    vi.mocked(dashboardApi.get).mockResolvedValue(board(['dashboard.read', 'dashboard.manage']))
    const manager = await mountView('/dashboards/1', { authorizationEnforced: true, permissions: ['dashboard.read', 'dashboard.manage'], tenantPermissions: [] })
    for (const t of ['edit', 'copy', 'delete']) expect(manager.wrapper.find(`[data-test="${t}"]`).exists()).toBe(true)
  })

  it('shows an empty state when the dashboard is missing or not visible', async () => {
    vi.mocked(dashboardApi.get).mockRejectedValue(httpError(404, 'DASHBOARD_NOT_FOUND'))
    const { wrapper } = await mountView()
    expect(wrapper.text()).toContain('仪表盘不存在或无权查看')
  })

  describe('editor', () => {
    const MOVED: DashboardWidget[] = WIDGETS.map((w) => (w.id === 'l1' ? { ...w, y: 5 } : w))

    function conflict(version: number, updatedByName: string) {
      return new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
        status: 409, data: { code: 'DASHBOARD_VERSION_CONFLICT', detail: '看板已被修改', version, updatedByName }, statusText: '', headers: {}, config: {} as never,
      } as never)
    }

    async function edit(wrapper: VueWrapper, widgets: DashboardWidget[] = MOVED) {
      wrapper.findComponent(GridEditor).vm.$emit('update:widgets', widgets)
      await settle()
    }

    beforeEach(() => {
      vi.spyOn(ElMessage, 'success').mockReturnValue(undefined as never)
      vi.spyOn(ElMessage, 'error').mockReturnValue(undefined as never)
    })

    afterEach(() => {
      vi.restoreAllMocks()
    })

    it('hides the editor from read-only users even with ?edit=1', async () => {
      const { wrapper } = await mountView('/dashboards/1?edit=1', { role: 'TENANT_VIEWER' })
      expect(wrapper.findComponent(GridEditor).exists()).toBe(false)
      expect(wrapper.find('[data-test="save"]').exists()).toBe(false)
      expect(wrapper.find('[data-test="screen"]').exists()).toBe(true)
    })

    it('saveSendsVersionFromEditStart', async () => {
      const { wrapper } = await mountView('/dashboards/1?edit=1')
      expect(wrapper.findComponent(GridEditor).exists()).toBe(true)
      await edit(wrapper)
      vi.mocked(dashboardApi.update).mockResolvedValue({ ...board(), version: 5, layout: { ...board().layout!, widgets: MOVED } })
      await wrapper.find('[data-test="save"]').trigger('click')
      await settle()
      expect(dashboardApi.update).toHaveBeenCalledWith(1, {
        name: '电站总览',
        description: '西北电站',
        scope: { type: 'SITE', siteCode: 'demo-site-1' },
        layout: { schema: 1, settings: { timeRange: { preset: '24h' }, refresh: '30s' }, widgets: MOVED },
        expectedVersion: 4,
      })
      // 下一次保存带服务端返回的新版本
      await edit(wrapper, WIDGETS)
      await wrapper.find('[data-test="save"]').trigger('click')
      await settle()
      expect(vi.mocked(dashboardApi.update).mock.calls[1][1].expectedVersion).toBe(5)
    })

    it('sends tenant-wide scope explicitly', async () => {
      vi.mocked(dashboardApi.get).mockResolvedValue({ ...board(), scope: { type: 'TENANT', code: null, name: null } })
      const { wrapper } = await mountView('/dashboards/1?edit=1')
      await edit(wrapper)
      vi.mocked(dashboardApi.update).mockResolvedValue({ ...board(), version: 5 })
      await wrapper.find('[data-test="save"]').trigger('click')
      await settle()
      expect(vi.mocked(dashboardApi.update).mock.calls[0][1].scope).toEqual({ type: 'TENANT' })
    })

    it('conflictOffersReloadOrSaveAsCopy', async () => {
      const { wrapper, router } = await mountView('/dashboards/1?edit=1')
      await edit(wrapper)
      vi.mocked(dashboardApi.update).mockRejectedValue(conflict(6, '张工'))
      await wrapper.find('[data-test="save"]').trigger('click')
      await settle()
      expect(document.body.textContent).toContain('看板已被 张工 修改')
      expect(document.querySelector('[data-test="conflict-reload"]')?.textContent).toContain('重新加载（丢弃我的修改）')

      // 另存为副本：用我的修改新建，范围与说明照抄
      vi.spyOn(ElMessageBox, 'prompt').mockResolvedValue({ value: '电站总览 副本', action: 'confirm' } as never)
      vi.mocked(dashboardApi.create).mockResolvedValue({ ...board(), id: 9, name: '电站总览 副本' })
      ;(document.querySelector('[data-test="conflict-copy"]') as HTMLElement).click()
      await settle()
      expect(dashboardApi.create).toHaveBeenCalledWith({
        name: '电站总览 副本',
        description: '西北电站',
        scope: { type: 'SITE', siteCode: 'demo-site-1' },
        layout: { schema: 1, settings: { timeRange: { preset: '24h' }, refresh: '30s' }, widgets: MOVED },
      })
      expect(router.currentRoute.value.params.id).toBe('9')
    })

    it('reloads the latest version and keeps editing after a conflict', async () => {
      const { wrapper } = await mountView('/dashboards/1?edit=1')
      await edit(wrapper)
      vi.mocked(dashboardApi.update).mockRejectedValueOnce(conflict(6, '张工'))
      await wrapper.find('[data-test="save"]').trigger('click')
      await settle()
      vi.mocked(dashboardApi.get).mockResolvedValue({ ...board(), version: 6 })
      ;(document.querySelector('[data-test="conflict-reload"]') as HTMLElement).click()
      await settle()
      expect(wrapper.findComponent(GridEditor).props('widgets')).toEqual(WIDGETS)
      await edit(wrapper)
      vi.mocked(dashboardApi.update).mockResolvedValue({ ...board(), version: 7 })
      await wrapper.find('[data-test="save"]').trigger('click')
      await settle()
      expect(vi.mocked(dashboardApi.update).mock.calls[1][1].expectedVersion).toBe(6)
    })

    it('unsavedChangesConfirmOnLeave', async () => {
      const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValue('cancel')
      const { wrapper, router } = await mountView('/dashboards/1?edit=1')
      // 没有修改：直接离开
      await router.push('/dashboards/1?edit=1&range=1h')
      await router.push('/dashboards/1')
      expect(confirm).not.toHaveBeenCalled()
      await router.push('/dashboards/1?edit=1')
      await settle()

      await edit(wrapper)
      await router.push('/dashboards')
      await settle()
      expect(confirm).toHaveBeenCalledTimes(1)
      expect(String(confirm.mock.calls[0][0])).toContain('未保存')
      expect(router.currentRoute.value.fullPath).toBe('/dashboards/1?edit=1')

      confirm.mockResolvedValue('confirm' as never)
      await router.push('/dashboards')
      await settle()
      expect(router.currentRoute.value.fullPath).toBe('/dashboards')
    })

    it('pointsInvalidLayoutToTheWidget', async () => {
      const { wrapper } = await mountView('/dashboards/1?edit=1')
      await edit(wrapper)
      vi.mocked(dashboardApi.update).mockRejectedValue(new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
        status: 400, data: { code: 'INVALID_LAYOUT', detail: '范围编码不合法', path: 'widgets[1].config.scope.code' }, statusText: '', headers: {}, config: {} as never,
      } as never))
      await wrapper.find('[data-test="save"]').trigger('click')
      await settle()
      expect(ElMessage.error).toHaveBeenCalledWith('组件「设备状态」：范围编码不合法')
      const cell = wrapper.find('[data-test="editor-cell"][data-id="s1"]')
      expect(cell.classes()).toContain('conflict')
      expect(wrapper.find('[data-test="editor-cell"][data-id="v1"]').classes()).not.toContain('conflict')
      // 改动布局后清除标红
      await edit(wrapper, WIDGETS)
      expect(wrapper.find('[data-test="editor-cell"][data-id="s1"]').classes()).not.toContain('conflict')
    })

    it('clearing the scope means tenant-wide for tenant-level managers', async () => {
      const { wrapper } = await mountView('/dashboards/1?edit=1')
      await wrapper.find('[data-test="board-settings"]').trigger('click')
      await settle()
      wrapper.findAllComponents(OrgTreeSelect).at(-1)!.vm.$emit('update:modelValue', null)
      await settle()
      ;(document.querySelector('[data-test="settings-apply"]') as HTMLElement).click()
      await settle()
      expect(document.body.textContent).not.toContain('请选择项目或站点')
      expect(wrapper.find('[data-test="board-scope"]').text()).toBe('全租户')
      vi.mocked(dashboardApi.update).mockResolvedValue({ ...board(), version: 5 })
      await wrapper.find('[data-test="save"]').trigger('click')
      await settle()
      expect(vi.mocked(dashboardApi.update).mock.calls[0][1].scope).toEqual({ type: 'TENANT' })
    })

    it('opens screen mode from the view page', async () => {
      const { wrapper, router } = await mountView('/dashboards/1?range=1h')
      await wrapper.find('[data-test="screen"]').trigger('click')
      await settle()
      expect(router.currentRoute.value.name).toBe('dashboard-screen')
      expect(router.currentRoute.value.params.id).toBe('1')
    })
  })

  it('renders the header, editor and settings in English', async () => {
    document.body.innerHTML = ''
    setLocale('en', { persist: false })
    const b = board()
    b.name = 'Plant'
    b.description = 'West plant'
    b.scope = { type: 'SITE', code: 'demo-site-1', name: 'East site' }
    b.layout!.widgets = WIDGETS.map((w) => ({ ...w, title: `W ${w.id}` }))
    vi.mocked(dashboardApi.get).mockResolvedValue(b)
    vi.mocked(telemetryApi.latestBatch).mockResolvedValue({ items: [{ deviceKey: 'dk1', deviceName: 'One', online: true, values: [{ identifier: 'pac', name: 'Power', value: 41.37, ts: 1, unit: 'kW', decimals: 2, type: 'DOUBLE', enumLabel: null }] }], missing: [] })
    const { wrapper } = await mountView('/dashboards/1?edit=1')
    expect(wrapper.text()).toContain('Site: East site')
    expect(wrapper.text()).toContain('Editing')
    expect(wrapper.text()).toContain('Add widget')
    expect(wrapper.text()).toContain('Updated')
    expect(wrapper.text()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
    await wrapper.find('[data-test="board-settings"]').trigger('click')
    await settle()
    expect(document.body.textContent).toContain('Dashboard settings')
    expect(document.body.textContent).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
  })
})
