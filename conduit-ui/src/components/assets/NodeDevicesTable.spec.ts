/**
 * NodeDevicesTable 组件测试（V0.6-A spec 3.3）：只有表格内只有一个产品时才能选数值列；数值按单位与小数位格式化、无样本显示「—」；
 * 当前页的最新值只请求一次，且已从物模型删除的已存列不请求（Review Focus 5）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import NodeDevicesTable from './NodeDevicesTable.vue'
import { deviceApi } from '@/api/devices'
import { thingModelApi } from '@/api/thingModel'
import { telemetryApi } from '@/api/telemetry'
import type { DeviceView, LatestBatchValue, ProductView, PropertyView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'

vi.mock('@/api/devices', () => ({ deviceApi: { list: vi.fn() } }))
vi.mock('@/api/thingModel', () => ({ thingModelApi: { list: vi.fn() } }))
vi.mock('@/api/telemetry', () => ({ telemetryApi: { latestBatch: vi.fn() } }))

function product(productKey: string, name: string): ProductView {
  return { productKey, name, description: null, codec: 'standard-json', nodeType: 'DIRECT', protocol: 'MQTT', httpOfflineMinutes: 10, propertyCount: 3, deviceCount: 2, onlineCount: 1, createdAt: '2026-12-01T00:00:00Z' }
}
const PRODUCTS = [product('pk1', '光伏逆变器'), product('pk2', '气象站')]

function device(deviceKey: string, productKey = 'pk1', patch: Partial<DeviceView> = {}): DeviceView {
  return {
    deviceKey, name: `设备-${deviceKey}`, productKey, status: 'ENABLED', online: true, lastReportAt: null, createdAt: '2026-12-01T00:00:00Z',
    siteCode: 's1', siteName: '西北光伏东区', assetCode: 'a1', assetName: '设备区', ...patch,
  }
}

function prop(identifier: string, name: string, patch: Partial<PropertyView> = {}): PropertyView {
  return {
    identifier, name, dataType: 'DOUBLE', unit: null, minValue: null, maxValue: null, decimals: null, enumItems: null,
    description: null, writable: false, createdAt: '', updatedAt: '', ...patch,
  }
}
const MODEL = [
  prop('pac', '交流功率', { unit: 'kW', decimals: 2 }),
  prop('eday', '日发电量', { unit: 'kWh', decimals: 1 }),
  prop('mode', '运行模式', { dataType: 'ENUM' }),
]

function value(identifier: string, v: LatestBatchValue['value'], patch: Partial<LatestBatchValue> = {}): LatestBatchValue {
  return { identifier, name: identifier, value: v, ts: v === null ? null : 1, unit: null, decimals: null, type: 'DOUBLE', enumLabel: null, ...patch }
}

async function mountTable() {
  const router = createTestRouter()
  await router.push('/home')
  const wrapper = mount(NodeDevicesTable, {
    props: { scope: { siteCode: 's1' }, products: PRODUCTS, canManage: false },
    global: { plugins: [createTestPinia(), router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return wrapper
}

describe('NodeDevicesTable', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    localStorage.clear()
    vi.mocked(thingModelApi.list).mockResolvedValue(MODEL)
    vi.mocked(telemetryApi.latestBatch).mockResolvedValue({ items: [], missing: [] })
  })

  it('valueColumnsOnlyWithSingleProduct', async () => {
    localStorage.setItem('conduit.assets.columns.pk1', JSON.stringify(['pac']))
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [device('dk1'), device('dk2', 'pk2')], total: 2, page: 1, size: 10 })
    const wrapper = await mountTable()
    expect(deviceApi.list).toHaveBeenLastCalledWith(expect.objectContaining({ siteCode: 's1', page: 1, size: 10 }))
    expect(wrapper.find('[data-test="value-columns"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="value-columns-hint"]').text()).toContain('按产品筛选')
    expect(telemetryApi.latestBatch).not.toHaveBeenCalled()
    // 「站点 / 资产」列
    expect(wrapper.find('.el-table').text()).toContain('西北光伏东区 / 设备区')

    // 按产品筛选后可选数值列
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [device('dk1')], total: 1, page: 1, size: 10 })
    const vm = wrapper.vm as unknown as { productKey: string; search: () => Promise<void> }
    vm.productKey = 'pk1'
    await vm.search()
    await settle()
    expect(deviceApi.list).toHaveBeenLastCalledWith(expect.objectContaining({ siteCode: 's1', productKey: 'pk1' }))
    expect(wrapper.find('[data-test="value-columns"]').exists()).toBe(true)
    expect(wrapper.find('.el-table__header').text()).toContain('交流功率')
    wrapper.unmount()
  })

  it('valuesFormattedByDecimalsAndDashWhenMissing', async () => {
    localStorage.setItem('conduit.assets.columns.pk1', JSON.stringify(['pac', 'eday', 'mode']))
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [device('dk1'), device('dk2')], total: 2, page: 1, size: 10 })
    vi.mocked(telemetryApi.latestBatch).mockResolvedValue({
      items: [
        {
          deviceKey: 'dk1', deviceName: '设备-dk1', online: true,
          values: [
            value('pac', 41.371, { unit: 'kW', decimals: 2 }),
            value('eday', null, { unit: 'kWh', decimals: 1 }),
            value('mode', 1, { type: 'ENUM', enumLabel: '运行' }),
          ],
        },
      ],
      missing: ['dk2'],
    })
    const wrapper = await mountTable()
    const rows = wrapper.findAll('.el-table__body tbody tr')
    const first = rows[0]!.findAll('[data-test="value-cell"]').map((c) => c.text())
    expect(first).toEqual(['41.37 kW', '—', '运行'])
    // 0 是有效值，不能显示成「—」；查不到的设备（missing）一律「—」
    const second = rows[1]!.findAll('[data-test="value-cell"]').map((c) => c.text())
    expect(second).toEqual(['—', '—', '—'])
    wrapper.unmount()
  })

  it('shows zero as a value, not a dash', async () => {
    localStorage.setItem('conduit.assets.columns.pk1', JSON.stringify(['pac']))
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [device('dk1')], total: 1, page: 1, size: 10 })
    vi.mocked(telemetryApi.latestBatch).mockResolvedValue({
      items: [{ deviceKey: 'dk1', deviceName: '', online: true, values: [value('pac', 0, { unit: 'kW', decimals: 2 })] }],
      missing: [],
    })
    const wrapper = await mountTable()
    expect(wrapper.find('[data-test="value-cell"]').text()).toBe('0.00 kW')
    wrapper.unmount()
  })

  it('latestFetchedOnceForCurrentPage', async () => {
    // old 已从物模型删除：不出现在列中，也不请求（Review Focus 5）
    localStorage.setItem('conduit.assets.columns.pk1', JSON.stringify(['old', 'pac']))
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [device('dk1'), device('dk2')], total: 2, page: 1, size: 10 })
    const wrapper = await mountTable()
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(1)
    expect(telemetryApi.latestBatch).toHaveBeenCalledWith([
      { deviceKey: 'dk1', properties: ['pac'] },
      { deviceKey: 'dk2', properties: ['pac'] },
    ])
    expect(wrapper.find('.el-table__header').text()).not.toContain('old')
    wrapper.unmount()
  })

  it('hides the assign button without device.manage and emits the selected devices with it', async () => {
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [device('dk1')], total: 1, page: 1, size: 10 })
    const readonly = await mountTable()
    expect(readonly.find('[data-test="assign"]').exists()).toBe(false)
    readonly.unmount()

    const router = createTestRouter()
    await router.push('/home')
    const wrapper = mount(NodeDevicesTable, {
      props: { scope: { siteCode: 's1' }, products: PRODUCTS, canManage: true },
      global: { plugins: [createTestPinia(), router, ElementPlus] },
      attachTo: document.body,
    })
    await settle()
    expect(wrapper.find('[data-test="assign"]').attributes('disabled')).toBeDefined()
    await wrapper.find('.el-table__body tbody tr .el-checkbox').trigger('click')
    await settle()
    await wrapper.find('[data-test="assign"]').trigger('click')
    expect(wrapper.emitted('assign')![0]![0]).toEqual([expect.objectContaining({ deviceKey: 'dk1' })])
    wrapper.unmount()
  })

  it('singleProductAcrossPagesAllowsValueColumns', async () => {
    localStorage.setItem('conduit.assets.columns.pk1', JSON.stringify(['pac']))
    // 节点 25 台、全部是 pk1：本页 2 台；size=1 的确认查询返回同样的总数
    vi.mocked(deviceApi.list).mockImplementation(async (q) =>
      q.size === 1 ? { items: [device('dk1')], total: 25, page: 1, size: 1 } : { items: [device(`dk${q.page}a`), device(`dk${q.page}b`)], total: 25, page: q.page, size: q.size },
    )
    const wrapper = await mountTable()
    const checks = () => vi.mocked(deviceApi.list).mock.calls.filter(([q]) => q.size === 1)
    expect(checks()).toHaveLength(1)
    expect(checks()[0]![0]).toEqual({ siteCode: 's1', productKey: 'pk1', page: 1, size: 1 })
    expect(wrapper.find('[data-test="value-columns"]').exists()).toBe(true)
    expect(telemetryApi.latestBatch).toHaveBeenLastCalledWith([
      { deviceKey: 'dk1a', properties: ['pac'] },
      { deviceKey: 'dk1b', properties: ['pac'] },
    ])

    // 翻页不重复确认
    await wrapper.findAll('.el-pager li').find((li) => li.text() === '2')!.trigger('click')
    await settle()
    expect(vi.mocked(deviceApi.list).mock.calls.at(-1)![0]).toEqual(expect.objectContaining({ page: 2, size: 10 }))
    expect(checks()).toHaveLength(1)
    expect(wrapper.find('[data-test="value-columns"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('does not claim several products when the single-product check says otherwise', async () => {
    vi.mocked(deviceApi.list).mockImplementation(async (q) =>
      q.size === 1 ? { items: [device('dk1')], total: 20, page: 1, size: 1 } : { items: [device('dk1'), device('dk2')], total: 25, page: 1, size: 10 },
    )
    const wrapper = await mountTable()
    expect(wrapper.find('[data-test="value-columns"]').exists()).toBe(false)
    const hint = wrapper.find('[data-test="value-columns-hint"]').text()
    expect(hint).toContain('按产品筛选')
    expect(hint).not.toContain('多个产品')
    expect(telemetryApi.latestBatch).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('links the empty state to the device list with the current site or asset', async () => {
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [], total: 0, page: 1, size: 10 })
    const wrapper = await mountTable()
    expect(wrapper.find('[data-test="devices-link"]').attributes('href')).toBe('/devices?siteCode=s1')
    await wrapper.setProps({ scope: { assetCode: 'a1', includeDescendants: true } })
    await settle()
    expect(wrapper.find('[data-test="devices-link"]').attributes('href')).toBe('/devices?assetCode=a1')
    wrapper.unmount()
  })
})
