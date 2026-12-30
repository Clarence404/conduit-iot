/** Modbus 采集的界面：点表编辑与保存、网关采集情况、设地址、试读 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import { collectorApi, type CollectedDevice, type CollectorView } from '@/api/collector'
import { thingModelApi } from '@/api/thingModel'
import type { DeviceView, PropertyView } from '@/api/types'
import { setLocale } from '@/i18n'
import { createTestRouter, settle } from '@/test/viewTestUtils'
import AddressDialog from './AddressDialog.vue'
import CollectorPanel from './CollectorPanel.vue'
import InstallGuideDialog from './InstallGuideDialog.vue'
import PointTablePanel from './PointTablePanel.vue'
import TestReadDialog from './TestReadDialog.vue'

vi.mock('@/api/collector', () => ({
  collectorApi: { points: vi.fn(), savePoints: vi.fn(), view: vi.fn(), saveAddresses: vi.fn(), startTestRead: vi.fn(), testRead: vi.fn() },
}))
vi.mock('@/api/thingModel', () => ({ thingModelApi: { list: vi.fn() } }))
vi.mock('@/api/devices', () => ({ getConnection: vi.fn().mockResolvedValue({ host: 'mqtt.example', port: 1883, tlsPort: 8883 }) }))

const property = (identifier: string, dataType = 'DOUBLE', patch: Partial<PropertyView> = {}) =>
  ({ identifier, name: `名称${identifier}`, dataType, unit: null, ...patch }) as PropertyView
const PROPERTIES = [property('Ua', 'DOUBLE', { unit: 'V' }), property('on', 'BOOL'), property('note', 'TEXT'), property('sum', 'DOUBLE', { expression: 'Ua' })]
const address = { host: '10.0.0.8', port: 502, framing: 'TCP' as const, unitId: 1, intervalSeconds: 60 }
const device = (patch: Partial<CollectedDevice> = {}): CollectedDevice => ({
  deviceKey: 'm1', name: '1 号配电柜', productKey: 'pk', productName: '电表', status: 'ENABLED', address, opcua: null, method: 'MODBUS', pointCount: 2, lastAt: Date.now(),
  lastOkAt: Date.now(), error: null, badPoints: [], pointErrors: {}, ...patch,
})
const view = (patch: Partial<CollectorView> = {}): CollectorView => ({
  version: 'v1', reportedVersion: 'v1', reportedAt: Date.now(), pendingBytes: 0, droppedBytes: 0, tooLarge: false, features: [], opcuaServers: [], devices: [device()], ...patch,
})
const gateway = { deviceKey: 'gw1', productKey: 'pk-gw', name: '网关', online: true } as DeviceView

async function panel(v: CollectorView, canManage = true, gw = gateway) {
  vi.mocked(collectorApi.view).mockResolvedValue(v)
  const router = createTestRouter()
  await router.push('/devices/gw1?tab=collector')
  const wrapper = mount(CollectorPanel, { props: { device: gw, canManage }, global: { plugins: [ElementPlus, router] }, attachTo: document.body })
  await settle()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  vi.mocked(thingModelApi.list).mockResolvedValue(PROPERTIES)
})

describe('PointTablePanel', () => {
  const open = async (canWrite = true) => {
    vi.mocked(collectorApi.points).mockResolvedValue([{ property: 'Ua', area: 'HOLDING_REGISTER', address: 0, dataType: 'FLOAT32' }])
    const wrapper = mount(PointTablePanel, { props: { productKey: 'pk', properties: PROPERTIES, canWrite }, global: { plugins: [ElementPlus] }, attachTo: document.body })
    await settle()
    return wrapper
  }

  it('adds the next collectable property after the last address and saves the whole table', async () => {
    const wrapper = await open()
    expect(wrapper.text()).toContain('(40001)')
    expect(wrapper.find('[data-test="save-bar"]').exists()).toBe(false)
    const vm = wrapper.vm as unknown as { add: () => void; save: () => Promise<void>; rows: { property: string; address: number }[] }
    vm.add()
    await flushPromises()
    expect(vm.rows[1]).toMatchObject({ property: 'on', address: 2 })
    expect(wrapper.find('[data-test="save-bar"]').exists()).toBe(true)
    // 文本与计算字段不能采集，已经没有可加的
    const warning = vi.spyOn(ElMessage, 'warning')
    vm.add()
    expect(vm.rows).toHaveLength(2)
    expect(warning).toHaveBeenCalled()

    vi.mocked(collectorApi.savePoints).mockImplementation(async (_key, points) => points)
    await vm.save()
    await flushPromises()
    expect(vi.mocked(collectorApi.savePoints).mock.calls[0]![1]).toHaveLength(2)
    expect(wrapper.find('[data-test="save-bar"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('shows text instead of inputs to read-only users', async () => {
    const wrapper = await open(false)
    expect(wrapper.text()).toContain('32 位浮点')
    expect(wrapper.findAll('input')).toHaveLength(0)
    expect(wrapper.text()).not.toContain('添加测点')
    wrapper.unmount()
  })
})

describe('CollectorPanel', () => {
  it('tells whether the collector is connected and why a device cannot be read', async () => {
    const wrapper = await panel(view({
      reportedVersion: 'old', pendingBytes: 3 * 1024 * 1024,
      devices: [device(), device({ deviceKey: 'm2', error: 'CONNECT_FAILED' }), device({ deviceKey: 'm3', badPoints: ['Ua'] }), device({ deviceKey: 'm4', address: null, lastAt: null }), device({ deviceKey: 'm5', pointCount: 0 })],
    }))
    const text = wrapper.text()
    for (const s of ['采集程序在线', '配置有改动', '3.0 MB', '正常', '连不上', '1 个测点读不了', '没有设置，不采集', '产品没有采集点表']) expect(text).toContain(s)
    wrapper.unmount()
  })

  it('guides the user before the first connection and hides write actions from read-only users', async () => {
    const wrapper = await panel(view({ reportedAt: null, reportedVersion: null }), false)
    expect(wrapper.text()).toContain('采集程序还没有连上来')
    expect(wrapper.text()).not.toContain('试读')
    expect(wrapper.text()).not.toContain('批量设置地址')
    wrapper.unmount()
  })

  it('renders in English', async () => {
    setLocale('en')
    const wrapper = await panel(view())
    expect(wrapper.text()).toContain('Collector online')
    expect(wrapper.text()).not.toMatch(/采集|正常/)
    wrapper.unmount()
    setLocale('zh-CN')
  })
})

describe('dialogs', () => {
  it('saves an address, and can stop collecting', async () => {
    vi.mocked(collectorApi.saveAddresses).mockResolvedValue(view())
    const wrapper = mount(AddressDialog, { props: { modelValue: true, gatewayKey: 'gw1', device: device() }, global: { plugins: [ElementPlus] }, attachTo: document.body })
    await settle()
    const click = (label: string) => Array.from(document.body.querySelectorAll('button')).find((b) => b.textContent?.trim() === label)!.click()
    click('试读')
    expect(wrapper.emitted('test')).toEqual([[address]])
    click('保存')
    await flushPromises()
    expect(collectorApi.saveAddresses).toHaveBeenLastCalledWith('gw1', [{ deviceKey: 'm1', address }])
    click('不再采集')
    await flushPromises()
    expect(collectorApi.saveAddresses).toHaveBeenLastCalledWith('gw1', [{ deviceKey: 'm1', address: null }])
    wrapper.unmount()
  })

  it('shows raw bytes next to converted values and explains failures', async () => {
    vi.mocked(collectorApi.startTestRead).mockResolvedValue('t1')
    vi.mocked(collectorApi.testRead).mockResolvedValue({
      done: true,
      points: [{ property: 'Ua', hex: '43 5C 19 9A', raw: 220.1, value: 220.1 }, { property: 'on', hex: '01', raw: 1, value: true }, { property: 'P', error: 'BAD_ADDRESS' }, { property: 'Q', hex: '7F C0 00 00' }],
    })
    const wrapper = mount(TestReadDialog, { props: { modelValue: true, gatewayKey: 'gw1', device: device() }, global: { plugins: [ElementPlus] }, attachTo: document.body })
    await settle()
    const text = document.body.textContent ?? ''
    for (const s of ['43 5C 19 9A', '220.1 V', '是', '设备说这个地址不存在', '不是有效数字']) expect(text).toContain(s)
    wrapper.unmount()
  })

  it('fills in the configuration file except for the secret', async () => {
    const wrapper = mount(InstallGuideDialog, { props: { modelValue: true, device: gateway }, global: { plugins: [ElementPlus] }, attachTo: document.body })
    await settle()
    const text = document.body.textContent ?? ''
    for (const s of ['COLLECTOR_MQTT_HOST=mqtt.example', 'COLLECTOR_MQTT_PORT=8883', 'COLLECTOR_MQTT_TLS=true', 'COLLECTOR_DEVICE_KEY=gw1', 'COLLECTOR_DEVICE_SECRET=<设备密钥>']) expect(text).toContain(s)
    wrapper.unmount()
  })
})
