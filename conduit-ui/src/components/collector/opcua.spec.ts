/** OPC UA 采集的界面：连接列表与弹窗、试连与信任证书、设备设置、点表与浏览选点、试读 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { collectorApi, opcuaApi, type CollectedDevice, type CollectorView, type OpcUaResult, type ServerView } from '@/api/collector'
import { thingModelApi } from '@/api/thingModel'
import type { DeviceView, PropertyView } from '@/api/types'
import { setLocale } from '@/i18n'
import { createTestRouter, settle } from '@/test/viewTestUtils'
import AddressDialog from './AddressDialog.vue'
import CollectorPanel from './CollectorPanel.vue'
import OpcUaBrowseDialog from './OpcUaBrowseDialog.vue'
import OpcUaPointPanel from './OpcUaPointPanel.vue'
import OpcUaReadDialog from './OpcUaReadDialog.vue'
import OpcUaServerDialog from './OpcUaServerDialog.vue'
import PointsTab from './PointsTab.vue'

vi.mock('@/api/collector', () => ({
  collectorApi: { points: vi.fn(), view: vi.fn(), saveAddresses: vi.fn() },
  opcuaApi: {
    points: vi.fn(), savePoints: vi.fn(), serverOptions: vi.fn(), saveServer: vi.fn(), deleteServer: vi.fn(), saveAddresses: vi.fn(),
    startTest: vi.fn(), startBrowse: vi.fn(), startRead: vi.fn(), result: vi.fn(),
  },
}))
vi.mock('@/api/thingModel', () => ({ thingModelApi: { list: vi.fn() } }))
vi.mock('@/api/devices', () => ({ getConnection: vi.fn() }))

const property = (identifier: string, dataType = 'DOUBLE', patch: Partial<PropertyView> = {}) =>
  ({ identifier, name: `名称${identifier}`, dataType, unit: null, ...patch }) as PropertyView
const PROPERTIES = [property('press', 'DOUBLE', { unit: 'MPa' }), property('run', 'BOOL')]
const server = (patch: Partial<ServerView> = {}): ServerView => ({
  id: 5, name: '1号线 PLC', url: 'opc.tcp://10.0.0.8:4840', security: 'SIGN_AND_ENCRYPT', account: 'plc1', fingerprint: 'ab'.repeat(32),
  deviceCount: 2, connected: true, error: null, detail: null, serverCertificate: null, ...patch,
})
const device = (patch: Partial<CollectedDevice> = {}): CollectedDevice => ({
  deviceKey: 'p1', name: '1号水泵', productKey: 'pk', productName: '水泵', status: 'ENABLED', address: null, method: 'OPCUA',
  opcua: { serverId: 5, nodeKey: 'Pump01', intervalSeconds: 10 }, pointCount: 2, lastAt: Date.now(), lastOkAt: Date.now(), error: null,
  badPoints: [], pointErrors: {}, ...patch,
})
const view = (patch: Partial<CollectorView> = {}): CollectorView => ({
  version: 'v1', reportedVersion: 'v1', reportedAt: Date.now(), pendingBytes: 0, droppedBytes: 0, tooLarge: false,
  features: ['modbus', 'opcua'], opcuaServers: [server()], devices: [device()], ...patch,
})
const result = (patch: Partial<OpcUaResult> = {}): OpcUaResult => ({
  done: true, error: null, detail: null, serverName: 'S7-1500', serverCertificate: null, collectorCertificate: null, nodes: [], more: false,
  points: [], ...patch,
})
const certificate = { subject: 'CN=PLC', notBefore: 0, notAfter: Date.now(), fingerprint: 'cd'.repeat(32) }
const options = { global: { plugins: [ElementPlus] }, attachTo: document.body }
const text = () => document.body.textContent ?? ''
const click = (label: string) => Array.from(document.body.querySelectorAll('button')).filter((b) => b.textContent?.trim() === label).at(-1)!.click()

async function panel(v: CollectorView, canManage = true) {
  vi.mocked(collectorApi.view).mockResolvedValue(v)
  const router = createTestRouter()
  await router.push('/devices/gw1?tab=collector')
  const wrapper = mount(CollectorPanel, {
    props: { device: { deviceKey: 'gw1', name: '网关', online: true } as DeviceView, canManage },
    global: { plugins: [ElementPlus, router] }, attachTo: document.body,
  })
  await settle()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
  vi.mocked(thingModelApi.list).mockResolvedValue(PROPERTIES)
})

describe('CollectorPanel with OPC UA', () => {
  it('lists connections and explains what is wrong', async () => {
    const wrapper = await panel(view({
      opcuaServers: [server(), server({ id: 6, name: '2号线', connected: false, error: 'SERVER_CERT_CHANGED', account: null }), server({ id: 7, name: '3号线', deviceCount: 0, connected: null })],
      devices: [device(), device({ deviceKey: 'p2', badPoints: ['press'], pointErrors: { press: 'BAD_QUALITY' } }), device({ deviceKey: 'p3', error: 'LOGIN_FAILED' })],
    }))
    const s = wrapper.text()
    for (const x of ['已连接', '账号 plc1', '服务器证书变了', '查看证书', '没有设备在用', 'Pump01', '10 秒', '1 个测点读不了', '账号或密码不对']) expect(s).toContain(x)
    expect(s).not.toContain('版本太旧')
    wrapper.unmount()
  })

  it('tells when the collector is too old, and hides write actions from read-only users', async () => {
    const wrapper = await panel(view({ features: [] }), false)
    expect(wrapper.text()).toContain('版本太旧')
    expect(wrapper.text()).not.toContain('添加连接')
    wrapper.unmount()
  })

  it('renders in English', async () => {
    setLocale('en')
    const wrapper = await panel(view({ opcuaServers: [server({ name: 'PLC', error: 'NOT_TRUSTED_BY_SERVER' })], devices: [] }))
    expect(wrapper.text()).toContain('Collector not trusted by the server')
    expect(wrapper.text()).not.toMatch(/[一-鿿]/)
    wrapper.unmount()
    setLocale('zh-CN')
  })
})

describe('OpcUaServerDialog', () => {
  it('shows the server certificate, trusts it on request, tests again and saves the fingerprint', async () => {
    vi.mocked(opcuaApi.startTest).mockResolvedValue('t1')
    vi.mocked(opcuaApi.result).mockResolvedValueOnce(result({ error: 'SERVER_CERT_UNTRUSTED', serverCertificate: certificate })).mockResolvedValue(result())
    vi.mocked(opcuaApi.saveServer).mockResolvedValue(view())
    const wrapper = mount(OpcUaServerDialog, { props: { modelValue: true, gatewayKey: 'gw1', server: server({ fingerprint: null }) }, ...options })
    await settle()
    expect(text()).toContain('COLLECTOR_OPCUA_PLC1_PASSWORD')
    click('测试连接')
    await settle()
    expect(text()).toContain('CN=PLC')
    expect(text()).toContain('CDCD CDCD')
    click('信任这个证书')
    await settle()
    expect(vi.mocked(opcuaApi.startTest).mock.calls[1]![1]).toMatchObject({ fingerprint: certificate.fingerprint, account: 'plc1' })
    expect(text()).toContain('连接成功：S7-1500。点「保存」后开始读取')
    click('保存')
    await flushPromises()
    expect(opcuaApi.saveServer).toHaveBeenCalledWith('gw1', expect.objectContaining({ name: '1号线 PLC', fingerprint: certificate.fingerprint }), 5)
    wrapper.unmount()
  })

  it('fetches the certificate right away when opened from "View certificate"', async () => {
    vi.mocked(opcuaApi.startTest).mockResolvedValue('t1')
    vi.mocked(opcuaApi.result).mockResolvedValue(result({ error: 'SERVER_CERT_UNTRUSTED', serverCertificate: certificate }))
    const wrapper = mount(OpcUaServerDialog, { props: { modelValue: true, gatewayKey: 'gw1', server: server({ fingerprint: null, error: 'SERVER_CERT_UNTRUSTED' }) }, ...options })
    await settle()
    expect(opcuaApi.startTest).toHaveBeenCalledTimes(1)
    expect(text()).toContain('CN=PLC')
    wrapper.unmount()
  })

  it('tells how to trust the collector on the server', async () => {
    vi.mocked(opcuaApi.startTest).mockResolvedValue('t1')
    vi.mocked(opcuaApi.result).mockResolvedValue(result({ error: 'NOT_TRUSTED_BY_SERVER', collectorCertificate: { ...certificate, subject: 'CN=Conduit Collector gw1' } }))
    const wrapper = mount(OpcUaServerDialog, { props: { modelValue: true, gatewayKey: 'gw1', server: server() }, ...options })
    await settle()
    click('测试连接')
    await settle()
    expect(text()).toContain('服务器还没有信任采集程序的证书')
    expect(text()).toContain('CN=Conduit Collector gw1')
    wrapper.unmount()
  })
})

describe('devices and reads', () => {
  it('saves the connection and identifier of a device, and can stop collecting', async () => {
    vi.mocked(opcuaApi.saveAddresses).mockResolvedValue(view())
    const wrapper = mount(AddressDialog, { props: { modelValue: true, gatewayKey: 'gw1', device: device(), servers: [server()] }, ...options })
    await settle()
    expect(text()).not.toContain('报文格式')
    click('试读')
    expect(wrapper.emitted('testOpcua')).toEqual([[{ serverId: 5, nodeKey: 'Pump01', intervalSeconds: 10 }]])
    click('保存')
    await flushPromises()
    expect(opcuaApi.saveAddresses).toHaveBeenLastCalledWith('gw1', [{ deviceKey: 'p1', address: { serverId: 5, nodeKey: 'Pump01', intervalSeconds: 10 } }])
    click('不再采集')
    await flushPromises()
    expect(opcuaApi.saveAddresses).toHaveBeenLastCalledWith('gw1', [{ deviceKey: 'p1', address: null }])
    wrapper.unmount()
  })

  it('lets the user choose the method only while the product has no point table', async () => {
    const wrapper = mount(AddressDialog, { props: { modelValue: true, gatewayKey: 'gw1', device: device({ method: null, opcua: null }), servers: [] }, ...options })
    await settle()
    expect(text()).toContain('采集方式')
    expect(text()).toContain('报文格式')
    wrapper.unmount()
  })

  it('shows raw values, quality and reasons', async () => {
    vi.mocked(opcuaApi.startRead).mockResolvedValue('r1')
    vi.mocked(opcuaApi.result).mockResolvedValue(result({
      points: [{ property: 'press', node: 'ns=3;s=a', type: 'Float', raw: '32.6', value: 3.26 }, { property: 'run', node: 'ns=3;s=b', raw: 'true', quality: 'Bad_SensorFailure', error: 'BAD_QUALITY' }],
    }))
    const wrapper = mount(OpcUaReadDialog, { props: { modelValue: true, gatewayKey: 'gw1', device: device() }, ...options })
    await settle()
    for (const s of ['32.6', '3.26 MPa', 'Bad_SensorFailure', '这个值不可信']) expect(text()).toContain(s)
    wrapper.unmount()
  })
})

describe('point table', () => {
  it('shows the point table of the protocol the product uses', async () => {
    vi.mocked(collectorApi.points).mockResolvedValue([])
    vi.mocked(opcuaApi.points).mockResolvedValue([{ property: 'press', node: 'ns=3;s={id}.P' }])
    const wrapper = mount(PointsTab, { props: { protocol: 'OPCUA', productKey: 'pk', properties: PROPERTIES, canWrite: true }, ...options })
    await settle()
    expect(wrapper.find('[data-test="nodes-table"]').exists()).toBe(true)
    await wrapper.setProps({ protocol: 'MODBUS' })
    await settle()
    expect(wrapper.find('[data-test="nodes-table"]').exists()).toBe(false)
    expect(collectorApi.points).toHaveBeenCalledWith('pk')
    wrapper.unmount()
  })

  it('refuses to save a row without a node, then saves', async () => {
    vi.mocked(opcuaApi.points).mockResolvedValue([])
    vi.mocked(opcuaApi.savePoints).mockImplementation(async (_key, points) => points)
    const wrapper = mount(OpcUaPointPanel, { props: { productKey: 'pk', properties: PROPERTIES, canWrite: true }, ...options })
    await settle()
    const vm = wrapper.vm as unknown as { add: () => void; save: () => Promise<void>; rows: { node: string }[] }
    vm.add()
    await vm.save()
    expect(opcuaApi.savePoints).not.toHaveBeenCalled()
    vm.rows[0]!.node = ' ns=3;s=a '
    await vm.save()
    expect(opcuaApi.savePoints).toHaveBeenCalledWith('pk', [{ property: 'press', node: 'ns=3;s=a', scale: null, offset: null }])
    expect(wrapper.emitted('saved')).toEqual([[1]])
    wrapper.unmount()
  })

  it('browses level by level, matches names and replaces the device name', async () => {
    vi.mocked(opcuaApi.serverOptions).mockResolvedValue([{ id: 5, name: '1号线 PLC', gatewayKey: 'gw1', gatewayName: '1号采集程序' }])
    vi.mocked(opcuaApi.startBrowse).mockResolvedValue('b1')
    const press = { node: 'nsu=urn:plc;s=Pump01.press', name: 'press', variable: true, children: false, type: 'Float', raw: '3.26' }
    const other = { ...press, node: 'nsu=urn:plc;s=Pump01.x', name: 'x' }
    vi.mocked(opcuaApi.result)
      .mockResolvedValueOnce(result({ nodes: [{ node: 'nsu=urn:plc;s=Pump01', name: 'Pump01', variable: false, children: true }] }))
      .mockResolvedValue(result({ nodes: [press, other], more: true }))
    const wrapper = mount(OpcUaBrowseDialog, { props: { modelValue: true, productKey: 'pk', properties: PROPERTIES, used: new Set<string>() }, ...options })
    await settle()
    expect(text()).toContain('1号采集程序 / 1号线 PLC')
    document.body.querySelector<HTMLElement>('.el-tree-node__content')!.click()
    await settle()
    for (const s of ['Float 3.26', '加载更多']) expect(text()).toContain(s)
    expect(opcuaApi.startBrowse).toHaveBeenLastCalledWith('gw1', 5, 'nsu=urn:plc;s=Pump01', 0)
    const vm = wrapper.vm as unknown as { toggle: (n: typeof press, on: boolean) => void; deviceName: string; add: () => void }
    vm.toggle(press, true)
    // 对不上名称的不会加进点表
    vm.toggle(other, true)
    vm.deviceName = 'Pump01'
    await settle()
    vm.add()
    expect(wrapper.emitted('add')).toEqual([[[{ property: 'press', node: 'nsu=urn:plc;s={id}.press' }]]])
    wrapper.unmount()
  })
})
