/**
 * AssetWorkbenchView 组件测试（V0.6-A spec 3.3）：从 query 选中节点、树搜索展开命中路径、TREE_TOO_LARGE 退回搜索模式、
 * 占位项目不可选、无 alarm.read 隐藏活跃告警卡、告警请求失败只让该卡显示「—」、可见时每 30 秒刷新概览卡与当前页数值（树不刷新）、
 * 无 device.manage 不显示「调整归属」、调整归属成功后刷新树与表格。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { AxiosError } from 'axios'
import AssetWorkbenchView from './AssetWorkbenchView.vue'
import AssignDevicesDialog from '@/components/assets/AssignDevicesDialog.vue'
import { assetApi, organizationApi, projectApi, siteApi } from '@/api/organization'
import { deviceStatsApi } from '@/api/deviceStats'
import { listAlarms } from '@/api/alarms'
import { deviceApi } from '@/api/devices'
import { productApi } from '@/api/products'
import { thingModelApi } from '@/api/thingModel'
import { telemetryApi } from '@/api/telemetry'
import type { DeviceView, OrgNodeType, OrgTreeNode, UserView } from '@/api/types'
import { invalidateOrgTree } from '@/utils/orgScope'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'

vi.mock('@/api/organization', () => ({
  organizationApi: { tree: vi.fn() },
  projectApi: { list: vi.fn() },
  siteApi: { list: vi.fn() },
  assetApi: { list: vi.fn() },
}))
vi.mock('@/api/deviceStats', () => ({ deviceStatsApi: { get: vi.fn() } }))
vi.mock('@/api/alarms', () => ({ listAlarms: vi.fn() }))
vi.mock('@/api/devices', () => ({ deviceApi: { list: vi.fn(), assignBatch: vi.fn() } }))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn() } }))
vi.mock('@/api/thingModel', () => ({ thingModelApi: { list: vi.fn() } }))
vi.mock('@/api/telemetry', () => ({ telemetryApi: { latestBatch: vi.fn() } }))

function node(type: OrgNodeType, code: string, children: OrgTreeNode[] = [], accessible = true): OrgTreeNode {
  return { type, code, name: `名称-${code}`, accessible, deviceCount: accessible ? 7 : null, directDeviceCount: accessible ? 0 : null, children }
}

/** 项目 p1 → 站点 s1 → 资产 a1 → a1-1；占位项目 p2 → 站点 s2 */
const TREE: OrgTreeNode[] = [
  node('PROJECT', 'p1', [node('SITE', 's1', [node('ASSET', 'a1', [node('ASSET', 'a1-1')])])]),
  node('PROJECT', 'p2', [node('SITE', 's2')], false),
]

function device(deviceKey: string): DeviceView {
  return { deviceKey, name: `设备-${deviceKey}`, productKey: 'pk1', status: 'ENABLED', online: true, lastReportAt: null, createdAt: '', siteCode: 's1', siteName: '名称-s1', assetCode: null, assetName: null }
}

function httpError(status: number, code: string) {
  return new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
    status, data: { code, detail: '失败' }, statusText: '', headers: {}, config: {} as never,
  } as never)
}

const mounted: VueWrapper[] = []

async function mountView(url = '/assets', user: Partial<UserView> = {}) {
  const router = createTestRouter()
  await router.push(url)
  await router.isReady()
  const wrapper = mount(AssetWorkbenchView, {
    global: { plugins: [createTestPinia(user), router, ElementPlus] },
    attachTo: document.body,
  })
  mounted.push(wrapper)
  await settle()
  return { wrapper, router }
}

/** 树里显示指定文字的节点内容元素 */
function treeNode(wrapper: VueWrapper, text: string) {
  return wrapper.findAll('.el-tree-node__content').find((n) => n.text().includes(text))!
}

describe('AssetWorkbenchView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    invalidateOrgTree()
    localStorage.clear()
    vi.mocked(organizationApi.tree).mockResolvedValue({ nodes: TREE, nodeCount: 6 })
    vi.mocked(deviceStatsApi.get).mockResolvedValue({ total: 5, enabled: 4, disabled: 1, retired: 0, online: 3, offline: 1 })
    vi.mocked(listAlarms).mockResolvedValue({ items: [], total: 2, page: 1, size: 1 })
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [device('dk1')], total: 1, page: 1, size: 10 })
    vi.mocked(productApi.list).mockResolvedValue({
      items: [{ productKey: 'pk1', name: '光伏逆变器', description: null, codec: 'standard-json', nodeType: 'DIRECT', protocol: 'MQTT', httpOfflineMinutes: 10, propertyCount: 1, deviceCount: 1, onlineCount: 1, createdAt: '' }],
      total: 1, page: 1, size: 100,
    })
    vi.mocked(thingModelApi.list).mockResolvedValue([
      { identifier: 'pac', name: '交流功率', dataType: 'DOUBLE', unit: 'kW', minValue: null, maxValue: null, decimals: 2, enumItems: null, description: null, writable: false, createdAt: '', updatedAt: '' },
    ])
    vi.mocked(telemetryApi.latestBatch).mockResolvedValue({ items: [], missing: [] })
  })

  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
    vi.useRealTimers()
  })

  it('shows a guiding empty state until a node is selected', async () => {
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="no-node"]').exists()).toBe(true)
    expect(deviceStatsApi.get).not.toHaveBeenCalled()
    expect(deviceApi.list).not.toHaveBeenCalled()
  })

  it('selectsNodeFromQuery', async () => {
    const { wrapper, router } = await mountView('/assets?node=SITE:s1')
    const header = wrapper.find('[data-test="node-header"]').text()
    expect(header).toContain('名称-s1')
    expect(header).toContain('站点')
    expect(header).toContain('名称-p1')
    expect(deviceStatsApi.get).toHaveBeenCalledWith({ siteCode: 's1' })
    expect(listAlarms).toHaveBeenCalledWith({ state: 'ACTIVE', siteCode: 's1', size: 1 })
    expect(deviceApi.list).toHaveBeenCalledWith(expect.objectContaining({ siteCode: 's1', page: 1, size: 10 }))
    expect(wrapper.find('[data-test="card-total"]').text()).toContain('5')
    expect(wrapper.find('[data-test="card-online"]').text()).toContain('3')
    expect(wrapper.find('[data-test="card-disabled"]').text()).toContain('1')
    expect(wrapper.find('[data-test="card-alarms"]').text()).toContain('2')
    expect(wrapper.find('.el-tree-node.is-current').text()).toContain('名称-s1')

    // 点选另一节点：同步到 query
    await treeNode(wrapper, '名称-p1').trigger('click')
    await settle()
    expect(router.currentRoute.value.query.node).toBe('PROJECT:p1')
    expect(deviceStatsApi.get).toHaveBeenLastCalledWith({ projectCode: 'p1' })
  })

  it('searchExpandsMatchingPath', async () => {
    const { wrapper } = await mountView()
    // 默认展开到站点：资产尚未渲染
    expect(wrapper.text()).toContain('名称-s1')
    expect(wrapper.text()).not.toContain('名称-a1-1')
    await wrapper.find('[data-test="tree-filter"] input').setValue('A1-1')
    await settle()
    const hit = treeNode(wrapper, '名称-a1-1')
    expect(hit.isVisible()).toBe(true)
    // 不命中的分支隐藏
    const other = wrapper.findAll('.el-tree-node').find((n) => n.find('.el-tree-node__content').text().includes('名称-p2'))!
    expect(other.isVisible()).toBe(false)
  })

  it('treeTooLargeFallsBackToSearch', async () => {
    vi.mocked(organizationApi.tree).mockRejectedValue(httpError(400, 'TREE_TOO_LARGE'))
    vi.mocked(projectApi.list).mockResolvedValue([])
    vi.mocked(siteApi.list).mockResolvedValue([
      { code: 'east', name: '西北光伏东区', projectCode: 'p1', timezone: 'Asia/Shanghai', status: 'ACTIVE', createdAt: '' } as never,
    ])
    vi.mocked(assetApi.list).mockResolvedValue([])
    const { wrapper, router } = await mountView()
    expect(wrapper.find('.el-tree').exists()).toBe(false)
    await wrapper.find('[data-test="org-search"] input').setValue('东区')
    await settle()
    const results = wrapper.findAll('[data-test="search-result"]')
    expect(results).toHaveLength(1)
    expect(results[0]!.text()).toContain('西北光伏东区')
    await results[0]!.trigger('click')
    await settle()
    expect(router.currentRoute.value.query.node).toBe('SITE:east')
    expect(wrapper.find('[data-test="node-header"]').text()).toContain('西北光伏东区')
    expect(deviceStatsApi.get).toHaveBeenLastCalledWith({ siteCode: 'east' })
  })

  it('placeholderNotSelectable', async () => {
    const { wrapper, router } = await mountView()
    const placeholder = treeNode(wrapper, '名称-p2')
    expect(placeholder.find('.asset-tree__node').classes()).toContain('is-placeholder')
    expect(placeholder.find('[data-test="node-count"]').exists()).toBe(false)
    await placeholder.trigger('click')
    await settle()
    expect(router.currentRoute.value.query.node).toBeUndefined()
    expect(wrapper.find('[data-test="no-node"]').exists()).toBe(true)
    // 占位项目出现在 query 中也不选中
    const direct = await mountView('/assets?node=PROJECT:p2')
    expect(direct.wrapper.find('[data-test="no-node"]').exists()).toBe(true)
    expect(deviceStatsApi.get).not.toHaveBeenCalled()
  })

  it('alarmCardHiddenWithoutAlarmRead', async () => {
    const perms = ['asset.read', 'device.read']
    const { wrapper } = await mountView('/assets?node=SITE:s1', { authorizationEnforced: true, permissions: perms, tenantPermissions: perms })
    expect(wrapper.find('[data-test="card-total"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="card-alarms"]').exists()).toBe(false)
    expect(listAlarms).not.toHaveBeenCalled()
  })

  it('alarmCardShowsDashOnError', async () => {
    vi.mocked(listAlarms).mockRejectedValue(httpError(503, 'X'))
    const { wrapper } = await mountView('/assets?node=SITE:s1')
    expect(wrapper.find('[data-test="card-alarms"]').text()).toContain('—')
    expect(wrapper.find('[data-test="card-total"]').text()).toContain('5')
    expect(wrapper.find('[data-test="card-online"]').text()).toContain('3')
  })

  it('shows — for online when Redis is unavailable', async () => {
    vi.mocked(deviceStatsApi.get).mockResolvedValue({ total: 5, enabled: 4, disabled: 1, retired: 0, online: null, offline: null })
    const { wrapper } = await mountView('/assets?node=SITE:s1')
    expect(wrapper.find('[data-test="card-online"]').text()).toContain('—')
    expect(wrapper.find('[data-test="card-online"]').text()).not.toContain('0')
  })

  it('refreshesCardsAndValuesEvery30sWhenVisible', async () => {
    vi.useFakeTimers()
    localStorage.setItem('conduit.assets.columns.pk1', JSON.stringify(['pac']))
    await mountView('/assets?node=SITE:s1')
    expect(deviceStatsApi.get).toHaveBeenCalledTimes(1)
    expect(listAlarms).toHaveBeenCalledTimes(1)
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(1)
    expect(organizationApi.tree).toHaveBeenCalledTimes(1)
    expect(deviceApi.list).toHaveBeenCalledTimes(1)

    await vi.advanceTimersByTimeAsync(29_000)
    expect(deviceStatsApi.get).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(1_500)
    expect(deviceStatsApi.get).toHaveBeenCalledTimes(2)
    expect(listAlarms).toHaveBeenCalledTimes(2)
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(2)
    // 树与设备列表不刷新
    expect(organizationApi.tree).toHaveBeenCalledTimes(1)
    expect(deviceApi.list).toHaveBeenCalledTimes(1)

    Object.defineProperty(document, 'hidden', { configurable: true, get: () => true })
    document.dispatchEvent(new Event('visibilitychange'))
    await vi.advanceTimersByTimeAsync(90_000)
    expect(deviceStatsApi.get).toHaveBeenCalledTimes(2)
    Object.defineProperty(document, 'hidden', { configurable: true, get: () => false })
    document.dispatchEvent(new Event('visibilitychange'))
    await vi.advanceTimersByTimeAsync(0)
    expect(deviceStatsApi.get).toHaveBeenCalledTimes(3)
  })

  it('refreshes immediately when a page opened in the background becomes visible', async () => {
    vi.useFakeTimers()
    Object.defineProperty(document, 'hidden', { configurable: true, get: () => true })
    try {
      await mountView('/assets?node=SITE:s1')
      expect(deviceStatsApi.get).toHaveBeenCalledTimes(1)
      await vi.advanceTimersByTimeAsync(60_000)
      expect(deviceStatsApi.get).toHaveBeenCalledTimes(1)
      Object.defineProperty(document, 'hidden', { configurable: true, get: () => false })
      document.dispatchEvent(new Event('visibilitychange'))
      await vi.advanceTimersByTimeAsync(0)
      expect(deviceStatsApi.get).toHaveBeenCalledTimes(2)
    } finally {
      Object.defineProperty(document, 'hidden', { configurable: true, get: () => false })
    }
  })

  it('hides 调整归属 without device.manage', async () => {
    const { wrapper } = await mountView('/assets?node=SITE:s1', { role: 'TENANT_VIEWER' })
    expect(wrapper.find('[data-test="device-table"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="assign"]').exists()).toBe(false)
    const admin = await mountView('/assets?node=SITE:s1')
    expect(admin.wrapper.find('[data-test="assign"]').exists()).toBe(true)
  })

  it('reloads the tree, the cards, the table and the values after an assignment', async () => {
    localStorage.setItem('conduit.assets.columns.pk1', JSON.stringify(['pac']))
    const { wrapper } = await mountView('/assets?node=SITE:s1')
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(1)
    expect(organizationApi.tree).toHaveBeenCalledTimes(1)
    wrapper.findComponent(AssignDevicesDialog).vm.$emit('assigned', { changed: 1, unchanged: 0 })
    await settle()
    expect(organizationApi.tree).toHaveBeenCalledTimes(2)
    expect(deviceApi.list).toHaveBeenCalledTimes(2)
    expect(deviceStatsApi.get).toHaveBeenCalledTimes(2)
    // 重新加载出同一组设备，数值也显式刷新
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(2)
  })

  it('labels the organization links as viewing, also for read-only users', async () => {
    const empty = await mountView('/assets', { role: 'TENANT_VIEWER' })
    expect(empty.wrapper.find('[data-test="no-node"]').text()).toContain('查看组织')
    const { wrapper } = await mountView('/assets?node=SITE:s1', { role: 'TENANT_VIEWER' })
    expect(wrapper.find('[data-test="node-header"]').text()).toContain('在「组织」页查看')
  })

  it('renders in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(organizationApi.tree).mockResolvedValue({ nodes: [{ type: 'PROJECT', code: 'p1', name: 'North', accessible: true, deviceCount: 1, directDeviceCount: 0, children: [{ type: 'SITE', code: 's1', name: 'East', accessible: true, deviceCount: 1, directDeviceCount: 1, children: [] }] }], nodeCount: 2 })
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [{ ...device('dk1'), name: 'Inverter', siteName: 'East' }], total: 1, page: 1, size: 10 })
    vi.mocked(productApi.list).mockResolvedValue({ items: [{ productKey: 'pk1', name: 'Inverters', description: null, codec: 'standard-json', nodeType: 'DIRECT', protocol: 'MQTT', httpOfflineMinutes: 10, propertyCount: 1, deviceCount: 1, onlineCount: 1, createdAt: '' }], total: 1, page: 1, size: 100 })
    const { wrapper } = await mountView('/assets?node=SITE:s1')
    expect(wrapper.find('.page-header').text()).toContain('Assets')
    expect(wrapper.find('[data-test="node-header"]').text()).toContain('Site')
    expect(wrapper.text()).toContain('Active alarms')
    expect(wrapper.text()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
  })
})
