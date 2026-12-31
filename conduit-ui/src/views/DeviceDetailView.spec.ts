/**
 * DeviceDetailView 组件测试：信息卡、「最新值 | 历史」标签与 ?tab= 同步（router.replace）、历史标签才挂载 HistoryPanel 并传入 ?props=、
 * 点击卡片跳到历史并只选中该测点、连接参数弹窗、编辑名称与启用状态、切换到另一台设备时清掉旧面包屑名称并重新加载，
 * 以及设备切换后旧设备的迟到响应（详情、最新值、保存编辑）被丢弃、新设备的最新值立即加载。
 * V0.6-B：历史标签的「导出」按设备行权限 telemetry.history.read 显示（没有行权限时回退到身份）。
 */
import { setLocale } from '@/i18n'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import DeviceDetailView from './DeviceDetailView.vue'
import HistoryPanel from '@/components/HistoryPanel.vue'
import LatestValuesPanel from '@/components/LatestValuesPanel.vue'
import ConnectionDialog from '@/components/ConnectionDialog.vue'
import CommandPanel from '@/components/CommandPanel.vue'
import ShadowPanel from '@/components/ShadowPanel.vue'
import CredentialPanel from '@/components/CredentialPanel.vue'
import DeviceFirmwarePanel from '@/components/DeviceFirmwarePanel.vue'
import SubDevicesPanel from '@/components/device/SubDevicesPanel.vue'
import RetireDeviceDialog from '@/components/RetireDeviceDialog.vue'
import { deviceApi } from '@/api/devices'
import { productApi } from '@/api/products'
import { thingModelApi } from '@/api/thingModel'
import type { DeviceView, PointView, UserView } from '@/api/types'
import { useCurrentPage } from '@/composables/useBreadcrumb'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'

vi.mock('@/api/devices', () => ({
  deviceApi: { list: vi.fn(), get: vi.fn(), create: vi.fn(), update: vi.fn(), resetSecret: vi.fn(), remove: vi.fn(), latest: vi.fn(), assignment: vi.fn(), retire: vi.fn() },
}))
vi.mock('@/api/products', () => ({
  productApi: { list: vi.fn(), get: vi.fn(), create: vi.fn(), update: vi.fn(), remove: vi.fn() },
}))
// 被 stub 的面板模块仍会被导入：一并 mock 掉它们依赖的接口与 ECharts
vi.mock('@/api/history', () => ({ historyApi: { query: vi.fn() } }))
vi.mock('@/api/thingModel', () => ({
  thingModelApi: { list: vi.fn(), create: vi.fn(), update: vi.fn(), remove: vi.fn(), exportModel: vi.fn(), importModel: vi.fn() },
}))
vi.mock('@/api/commands', () => ({ commandApi: { issue: vi.fn(), list: vi.fn(), get: vi.fn() } }))
vi.mock('@/api/services', () => ({ serviceApi: { list: vi.fn(), create: vi.fn(), update: vi.fn(), remove: vi.fn() } }))
vi.mock('@/api/shadow', () => ({ shadowApi: { get: vi.fn(), patch: vi.fn(), resync: vi.fn() } }))
vi.mock('@/api/credentials', () => ({ credentialApi: { issue: vi.fn(), list: vi.fn(), cancel: vi.fn() } }))
vi.mock('@/api/ota', () => ({
  firmwareApi: { list: vi.fn(), upload: vi.fn(), remove: vi.fn() },
  otaUpgradeApi: { issue: vi.fn(), list: vi.fn(), cancel: vi.fn() },
}))
vi.mock('@/utils/echarts', () => ({
  chartLocale: () => 'ZH', echarts: { init: vi.fn(), connect: vi.fn(), disconnect: vi.fn() } }))

function device(patch: Partial<DeviceView> = {}): DeviceView {
  return {
    deviceKey: 'dk1',
    name: '1号楼配电室 电表01',
    productKey: 'pk1',
    status: 'ENABLED',
    online: true,
    lastReportAt: null,
    createdAt: '2026-10-01T00:00:00Z',
    ...patch,
  }
}

async function mountAt(path: string, user: Partial<UserView> = {}) {
  const pinia = createTestPinia(user)
  const router = createTestRouter()
  await router.push(path)
  await router.isReady()
  const replace = vi.spyOn(router, 'replace')
  const push = vi.spyOn(router, 'push')
  const wrapper = mount(DeviceDetailView, {
    props: { deviceKey: 'dk1' },
    global: { plugins: [pinia, router, ElementPlus], stubs: { HistoryPanel: true, LatestValuesPanel: true, CommandPanel: true, ShadowPanel: true, CredentialPanel: true, DeviceFirmwarePanel: true, SubDevicesPanel: true } },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, router, replace, push }
}

function activeTabLabel(wrapper: ReturnType<typeof mount>) {
  return wrapper.find('.el-tabs__item.is-active').text()
}

describe('DeviceDetailView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(deviceApi.get).mockResolvedValue(device())
    vi.mocked(deviceApi.latest).mockResolvedValue({ deviceKey: 'dk1', values: [] })
    vi.mocked(thingModelApi.list).mockResolvedValue([])
    vi.mocked(productApi.get).mockResolvedValue({
      productKey: 'pk1',
      name: '三相电表（演示）',
      description: null,
      codec: 'standard-json', nodeType: 'DIRECT', protocol: 'MQTT', httpOfflineMinutes: 10,
      propertyCount: 8,
      deviceCount: 100,
      onlineCount: 100,
      createdAt: '2026-10-01T00:00:00Z',
    })
  })

  it('falls back to the default tab when ?tab=alarms is opened without alarm.read', async () => {
    const { wrapper } = await mountAt('/devices/dk1?tab=alarms', { authorizationEnforced: true, permissions: ['device.read'], tenantPermissions: [] })
    expect(wrapper.find('.el-tabs__item.is-active').text()).toBe('最新值')
    wrapper.unmount()
  })

  it('shows the info card and the latest values without mounting the history panel', async () => {
    const { wrapper } = await mountAt('/devices/dk1')

    const card = wrapper.find('.info-card')
    expect(card.find('h2').text()).toBe('1号楼配电室 电表01')
    expect(card.text()).toContain('三相电表（演示）')
    expect(card.text()).toContain('在线')
    expect(card.text()).toContain('启用')
    expect(activeTabLabel(wrapper)).toBe('最新值')
    expect(wrapper.findComponent(LatestValuesPanel).props('deviceKey')).toBe('dk1')
    // 物模型已取回（thingModelApi.list 返回），最新值面板可以开始查趋势
    expect(wrapper.findComponent(LatestValuesPanel).props('modelReady')).toBe(true)
    expect(wrapper.findComponent(HistoryPanel).exists()).toBe(false)
    wrapper.unmount()
  })

  it('opens the history tab from the query and passes the device, product and ?props=', async () => {
    const { wrapper } = await mountAt('/devices/dk1?tab=history&props=Ua,Ub')

    expect(activeTabLabel(wrapper)).toBe('历史')
    const panel = wrapper.findComponent(HistoryPanel)
    expect(panel.props('deviceKey')).toBe('dk1')
    expect(panel.props('productKey')).toBe('pk1')
    expect(panel.props('initialProps')).toEqual(['Ua', 'Ub'])
    expect(wrapper.findComponent(LatestValuesPanel).exists()).toBe(false)
    wrapper.unmount()
  })

  it('writes the clicked tab to the query with replace, not push', async () => {
    const { wrapper, router, replace, push } = await mountAt('/devices/dk1')

    await wrapper.find('#tab-history').trigger('click')
    await settle()

    expect(replace).toHaveBeenCalledWith({ query: { tab: 'history' } })
    expect(push).not.toHaveBeenCalled()
    expect(router.currentRoute.value.query).toEqual({ tab: 'history' })
    expect(wrapper.findComponent(HistoryPanel).exists()).toBe(true)

    await wrapper.find('#tab-latest').trigger('click')
    await settle()
    expect(router.currentRoute.value.query).toEqual({})
    expect(wrapper.findComponent(HistoryPanel).exists()).toBe(false)
    wrapper.unmount()
  })

  it('opens the history of a clicked card with only that property selected', async () => {
    const { wrapper, router, replace } = await mountAt('/devices/dk1')

    wrapper.findComponent(LatestValuesPanel).vm.$emit('open-history', 'Ua')
    await settle()

    expect(replace).toHaveBeenCalledWith({ query: { tab: 'history', props: 'Ua' } })
    expect(router.currentRoute.value.query).toEqual({ tab: 'history', props: 'Ua' })
    expect(wrapper.findComponent(HistoryPanel).props('initialProps')).toEqual(['Ua'])
    wrapper.unmount()
  })

  it('lets the history panel export only with telemetry.history.read on the device', async () => {
    vi.mocked(deviceApi.get).mockResolvedValue(device({ permissions: ['device.read', 'telemetry.history.read'] }))
    const allowed = await mountAt('/devices/dk1?tab=history')
    expect(allowed.wrapper.findComponent(HistoryPanel).props('canExport')).toBe(true)
    allowed.wrapper.unmount()

    vi.mocked(deviceApi.get).mockResolvedValue(device({ permissions: ['device.read'] }))
    const denied = await mountAt('/devices/dk1?tab=history')
    expect(denied.wrapper.findComponent(HistoryPanel).props('canExport')).toBe(false)
    denied.wrapper.unmount()
  })

  it('opens the control tab from the query and passes the device, online state and command permission', async () => {
    const { wrapper } = await mountAt('/devices/dk1?tab=control')

    expect(activeTabLabel(wrapper)).toBe('控制')
    const panel = wrapper.findComponent(CommandPanel)
    expect(panel.props('deviceKey')).toBe('dk1')
    expect(panel.props('productKey')).toBe('pk1')
    expect(panel.props('online')).toBe(true)
    expect(panel.props('canCommand')).toBe(true)
    expect(wrapper.findComponent(LatestValuesPanel).exists()).toBe(false)
    wrapper.unmount()
  })

  it('unmounts the control panel when leaving the control tab, so its polling stops', async () => {
    const { wrapper } = await mountAt('/devices/dk1?tab=control')
    expect(wrapper.findComponent(CommandPanel).exists()).toBe(true)

    await wrapper.find('#tab-latest').trigger('click')
    await settle()

    expect(wrapper.findComponent(CommandPanel).exists()).toBe(false)
    wrapper.unmount()
  })

  it('takes the command permission from the device row, falling back to the role', async () => {
    vi.mocked(deviceApi.get).mockResolvedValue(device({ permissions: ['device.read', 'device.manage'] }))
    const row = await mountAt('/devices/dk1?tab=control')
    expect(row.wrapper.findComponent(CommandPanel).props('canCommand')).toBe(false)
    row.wrapper.unmount()

    vi.mocked(deviceApi.get).mockResolvedValue(device({ permissions: ['device.read', 'device.command'] }))
    const granted = await mountAt('/devices/dk1?tab=control', { role: 'TENANT_VIEWER' })
    expect(granted.wrapper.findComponent(CommandPanel).props('canCommand')).toBe(true)
    granted.wrapper.unmount()

    vi.mocked(deviceApi.get).mockResolvedValue(device())
    const viewer = await mountAt('/devices/dk1?tab=control', { role: 'TENANT_VIEWER' })
    expect(viewer.wrapper.findComponent(CommandPanel).props('canCommand')).toBe(false)
    viewer.wrapper.unmount()
  })

  it('opens the credential tab from the query and passes the device and the rotate permission (V0.4-B)', async () => {
    const { wrapper } = await mountAt('/devices/dk1?tab=credential')

    expect(activeTabLabel(wrapper)).toBe('凭据')
    const panel = wrapper.findComponent(CredentialPanel)
    expect(panel.props('device')).toMatchObject({ deviceKey: 'dk1' })
    expect(panel.props('canRotate')).toBe(true)
    wrapper.unmount()

    vi.mocked(deviceApi.get).mockResolvedValue(device({ permissions: ['device.read', 'device.manage'] }))
    const row = await mountAt('/devices/dk1?tab=credential')
    expect(row.wrapper.findComponent(CredentialPanel).props('canRotate')).toBe(false)
    row.wrapper.unmount()
  })

  it('opens the firmware tab from the query and passes the device and the command permission (V0.4-C)', async () => {
    const { wrapper } = await mountAt('/devices/dk1?tab=firmware')

    expect(activeTabLabel(wrapper)).toBe('固件')
    const panel = wrapper.findComponent(DeviceFirmwarePanel)
    expect(panel.props('device')).toMatchObject({ deviceKey: 'dk1' })
    expect(panel.props('canCommand')).toBe(true)
    // 固件标签重读了设备视图：信息卡随之更新
    panel.vm.$emit('updated', device({ name: '改名后的电表' }))
    await settle()
    expect(wrapper.find('.info-card h2').text()).toBe('改名后的电表')
    wrapper.unmount()

    const viewer = await mountAt('/devices/dk1?tab=firmware', { role: 'TENANT_VIEWER' })
    expect(viewer.wrapper.findComponent(DeviceFirmwarePanel).props('canCommand')).toBe(false)
    viewer.wrapper.unmount()

    vi.mocked(deviceApi.get).mockResolvedValue(device({ status: 'RETIRED', online: false }))
    const retired = await mountAt('/devices/dk1?tab=firmware')
    expect(retired.wrapper.findComponent(DeviceFirmwarePanel).props('canCommand')).toBe(false)
    retired.wrapper.unmount()
  })

  it('offers 更多 → 退役 to a manager and opens the confirmation dialog', async () => {
    const { wrapper } = await mountAt('/devices/dk1')

    expect(wrapper.find('[data-test="device-more"]').exists()).toBe(true)
    const vm = wrapper.vm as unknown as { onMore(cmd: string): void }
    vm.onMore('retire')
    await settle()
    expect(wrapper.findComponent(RetireDeviceDialog).props('modelValue')).toBe(true)
    expect(wrapper.findComponent(RetireDeviceDialog).props('deviceKey')).toBe('dk1')

    // 退役成功：页面换成退役状态
    wrapper.findComponent(RetireDeviceDialog).vm.$emit('retired', device({ status: 'RETIRED', online: false }))
    await settle()
    expect(wrapper.find('[data-test="retired-banner"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="device-more"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('hides 更多 from a viewer', async () => {
    const { wrapper } = await mountAt('/devices/dk1', { role: 'TENANT_VIEWER' })
    expect(wrapper.find('[data-test="device-more"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('shows a banner on a retired device and hides control, shadow, credential and other write actions', async () => {
    vi.mocked(deviceApi.get).mockResolvedValue(device({ status: 'RETIRED', online: false }))
    const control = await mountAt('/devices/dk1?tab=control')
    expect(control.wrapper.find('[data-test="retired-banner"]').text()).toContain('该设备已退役')
    expect(control.wrapper.find('.info-card').text()).toContain('已退役')
    expect(control.wrapper.findComponent(CommandPanel).props('canCommand')).toBe(false)
    const labels = control.wrapper.findAll('button').map((b) => b.text())
    expect(labels).not.toContain('编辑')
    expect(labels).not.toContain('调整归属')
    expect(control.wrapper.find('[data-test="device-more"]').exists()).toBe(false)
    control.wrapper.unmount()

    const shadow = await mountAt('/devices/dk1?tab=shadow')
    expect(shadow.wrapper.findComponent(ShadowPanel).props('canCommand')).toBe(false)
    shadow.wrapper.unmount()

    const credential = await mountAt('/devices/dk1?tab=credential')
    expect(credential.wrapper.findComponent(CredentialPanel).props('canRotate')).toBe(false)
    credential.wrapper.unmount()
  })

  it('opens the connection dialog from the info card', async () => {
    const { wrapper } = await mountAt('/devices/dk1')

    await wrapper.findAll('.info-card button').find((b) => b.text() === '连接参数')!.trigger('click')

    expect(wrapper.findComponent(ConnectionDialog).props('modelValue')).toBe(true)
    wrapper.unmount()
  })

  it('edits the name and the enabled state', async () => {
    vi.mocked(deviceApi.update).mockResolvedValue(device({ name: '1号楼配电室 电表99', status: 'DISABLED' }))
    const { wrapper } = await mountAt('/devices/dk1')
    const vm = wrapper.vm as unknown as {
      editVisible: boolean
      editForm: { name: string; enabled: boolean }
      saveEdit(): Promise<void>
    }

    await wrapper.findAll('.info-card button').find((b) => b.text() === '编辑')!.trigger('click')
    expect(vm.editVisible).toBe(true)
    expect(vm.editForm).toEqual({ name: '1号楼配电室 电表01', enabled: true })

    vm.editForm.name = ' 1号楼配电室 电表99 '
    vm.editForm.enabled = false
    await vm.saveEdit()
    await settle()

    expect(deviceApi.update).toHaveBeenCalledWith('dk1', '1号楼配电室 电表99', 'DISABLED')
    expect(vm.editVisible).toBe(false)
    expect(wrapper.find('.info-card h2').text()).toBe('1号楼配电室 电表99')
    expect(wrapper.find('.info-card').text()).toContain('禁用')
    wrapper.unmount()
  })

  it('shows the connection parameters of the protocol the product uses', async () => {
    vi.mocked(deviceApi.get).mockResolvedValue(device({ protocol: null, productProtocol: 'HTTP' }))
    const { wrapper } = await mountAt('/devices/dk1')
    expect(wrapper.findComponent({ name: 'ConnectionDialog' }).props('protocol')).toBe('HTTP')
    wrapper.unmount()
  })

  it('hides 编辑 from a viewer but keeps the connection parameters', async () => {
    const { wrapper } = await mountAt('/devices/dk1', { role: 'TENANT_VIEWER' })

    const labels = wrapper.findAll('.info-card button').map((b) => b.text())
    expect(labels).toContain('连接参数')
    expect(labels).not.toContain('编辑')
    wrapper.unmount()
  })

  it('shows a result page when the device cannot be loaded', async () => {
    vi.mocked(deviceApi.get).mockRejectedValue(new Error('设备不存在: dk1'))
    const { wrapper } = await mountAt('/devices/dk1')

    expect(wrapper.text()).toContain('无法加载设备')
    wrapper.unmount()
  })

  it('clears the breadcrumb name and reloads when the device changes while the component is reused', async () => {
    const { wrapper } = await mountAt('/devices/dk1')
    const { breadcrumb } = (wrapper.vm.$ as unknown as { appContext: { app: { runWithContext<T>(fn: () => T): T } } }).appContext.app.runWithContext(
      () => useCurrentPage(),
    )
    expect(breadcrumb.value.at(-1)?.label).toBe('1号楼配电室 电表01')

    // 设备 B 的详情还没返回：面包屑不能还显示设备 A 的名称
    let resolveB: (d: DeviceView) => void = () => {}
    vi.mocked(deviceApi.get).mockReturnValue(new Promise<DeviceView>((r) => (resolveB = r)))
    await wrapper.setProps({ deviceKey: 'dk2' })
    await settle()

    expect(deviceApi.get).toHaveBeenLastCalledWith('dk2')
    expect(breadcrumb.value.map((b) => b.label)).not.toContain('1号楼配电室 电表01')
    expect(wrapper.find('.info-card').exists()).toBe(false)

    resolveB(device({ deviceKey: 'dk2', name: '2号楼配电室 电表02' }))
    await settle()
    expect(breadcrumb.value.at(-1)?.label).toBe('2号楼配电室 电表02')
    expect(wrapper.find('.info-card h2').text()).toBe('2号楼配电室 电表02')
    wrapper.unmount()
  })
  /** 取得页面的面包屑最后一级文字，用来断言面包屑没被旧设备污染 */
  function crumbOf(wrapper: Awaited<ReturnType<typeof mountAt>>['wrapper']) {
    const { breadcrumb } = (wrapper.vm.$ as unknown as { appContext: { app: { runWithContext<T>(fn: () => T): T } } }).appContext.app.runWithContext(
      () => useCurrentPage(),
    )
    return breadcrumb
  }

  function deferred<T>() {
    let resolve!: (value: T) => void
    const promise = new Promise<T>((r) => (resolve = r))
    return { promise, resolve }
  }

  it('drops the device detail of the previous device that arrives after switching', async () => {
    const lateA = deferred<DeviceView>()
    vi.mocked(deviceApi.get).mockReturnValueOnce(lateA.promise)
    const { wrapper } = await mountAt('/devices/dk1')
    const breadcrumb = crumbOf(wrapper)

    vi.mocked(deviceApi.get).mockResolvedValueOnce(device({ deviceKey: 'dk2', name: '2号楼配电室 电表02' }))
    await wrapper.setProps({ deviceKey: 'dk2' })
    await settle()
    lateA.resolve(device({ deviceKey: 'dk1', name: '1号楼配电室 电表01' }))
    await settle()

    expect(wrapper.find('.info-card h2').text()).toBe('2号楼配电室 电表02')
    expect(breadcrumb.value.at(-1)?.label).toBe('2号楼配电室 电表02')
    wrapper.unmount()
  })

  it('drops the latest values of the previous device that arrive after switching', async () => {
    const stale: PointView = { identifier: 'Ua', name: null, value: 220, ts: 1_000, unit: null, decimals: null, enumLabel: null }
    const lateA = deferred<{ deviceKey: string; values: PointView[] }>()
    vi.mocked(deviceApi.latest).mockReturnValueOnce(lateA.promise)
    const { wrapper } = await mountAt('/devices/dk1')

    vi.mocked(deviceApi.get).mockResolvedValueOnce(device({ deviceKey: 'dk2', name: '2号楼配电室 电表02' }))
    await wrapper.setProps({ deviceKey: 'dk2' })
    await settle()
    lateA.resolve({ deviceKey: 'dk1', values: [stale] })
    await settle()

    expect(wrapper.findComponent(LatestValuesPanel).props('values')).toEqual([])
    // 旧设备的采样时间也不能推进新设备信息卡的「最后上报」
    expect(wrapper.find('.info-card').text()).toContain('最后上报：—')
    wrapper.unmount()
  })

  it('loads the latest values of the new device immediately after switching', async () => {
    const { wrapper } = await mountAt('/devices/dk1')
    vi.mocked(deviceApi.latest).mockClear()
    vi.mocked(deviceApi.get).mockResolvedValueOnce(device({ deviceKey: 'dk2', name: '2号楼配电室 电表02' }))

    await wrapper.setProps({ deviceKey: 'dk2' })
    await settle()

    expect(deviceApi.latest).toHaveBeenCalledWith('dk2')
    wrapper.unmount()
  })

  it('does not write a save of the previous device onto the new device page and keeps saving correct', async () => {
    const lateSave = deferred<DeviceView>()
    vi.mocked(deviceApi.update).mockReturnValueOnce(lateSave.promise)
    const { wrapper } = await mountAt('/devices/dk1')
    const breadcrumb = crumbOf(wrapper)
    const vm = wrapper.vm as unknown as {
      editVisible: boolean
      saving: boolean
      editForm: { name: string; enabled: boolean }
      openEdit(): void
      saveEdit(): Promise<void>
    }
    vm.openEdit()
    vm.editForm.name = '改名中'
    const saving = vm.saveEdit()
    expect(vm.saving).toBe(true)

    vi.mocked(deviceApi.get).mockResolvedValueOnce(device({ deviceKey: 'dk2', name: '2号楼配电室 电表02' }))
    await wrapper.setProps({ deviceKey: 'dk2' })
    await settle()
    expect(vm.saving).toBe(false)

    lateSave.resolve(device({ deviceKey: 'dk1', name: '改名中' }))
    await saving
    await settle()

    expect(wrapper.find('.info-card h2').text()).toBe('2号楼配电室 电表02')
    expect(breadcrumb.value.at(-1)?.label).toBe('2号楼配电室 电表02')
    expect(vm.saving).toBe(false)
    wrapper.unmount()
  })

  it('has no 子设备 tab for a non-gateway device (V0.4-D)', async () => {
    const { wrapper } = await mountAt('/devices/dk1')

    expect(wrapper.find('#tab-subdevices').exists()).toBe(false)
    wrapper.unmount()
  })

  it('shows the 子设备 tab for a gateway device and mounts the panel with the write permission', async () => {
    vi.mocked(productApi.get).mockResolvedValue({
      productKey: 'pk1', name: '配电房网关', description: null, codec: 'standard-json', nodeType: 'GATEWAY', protocol: 'MQTT', httpOfflineMinutes: 10,
      propertyCount: 0, deviceCount: 1, onlineCount: 1, createdAt: '2026-10-01T00:00:00Z',
    })
    const { wrapper } = await mountAt('/devices/dk1?tab=subdevices')

    expect(activeTabLabel(wrapper)).toBe('子设备')
    const panel = wrapper.findComponent(SubDevicesPanel)
    expect(panel.exists()).toBe(true)
    expect(panel.props('canManage')).toBe(true)
    wrapper.unmount()
  })

  it('shows 经网关 X 接入 as a link to the gateway and 经网关 next to the online state for a sub-device', async () => {
    vi.mocked(deviceApi.get).mockResolvedValue(device({ gatewayKey: 'gw1', gatewayName: '1号网关', onlineVia: 'gateway:gw1' }))
    const { wrapper } = await mountAt('/devices/dk1')

    const access = wrapper.find('[data-test="access-info"]')
    expect(access.text()).toContain('经网关 1号网关 接入')
    expect(access.find('a').attributes('href')).toContain('/devices/gw1')
    expect(wrapper.find('[data-test="via-gateway"]').text()).toBe('经网关')
    wrapper.unmount()
  })

  it('shows 经网关（无权查看） when the gateway is outside the caller\'s scope', async () => {
    vi.mocked(deviceApi.get).mockResolvedValue(device({ gatewayKey: null, gatewayName: null, hasGateway: true }))
    const { wrapper } = await mountAt('/devices/dk1')

    const access = wrapper.find('[data-test="access-info"]')
    expect(access.text()).toContain('经网关（无权查看）')
    expect(access.text()).not.toContain('直连')
    expect(access.find('a').exists()).toBe(false)
    wrapper.unmount()
  })

  it('shows a plain 经网关 tag without name or link when onlineVia is a bare "gateway" (gateway out of scope)', async () => {
    vi.mocked(deviceApi.get).mockResolvedValue(device({ gatewayKey: null, gatewayName: null, hasGateway: true, onlineVia: 'gateway' }))
    const { wrapper } = await mountAt('/devices/dk1')

    expect(wrapper.find('[data-test="via-gateway"]').text()).toBe('经网关')
    expect(wrapper.find('[data-test="access-info"]').find('a').exists()).toBe(false)
    wrapper.unmount()
  })

  it('shows the protocol in use, and points out when the product is set to another one', async () => {
    vi.mocked(deviceApi.get).mockResolvedValue(device({ onlineVia: 'direct', protocol: 'MQTT', productProtocol: 'HTTP' }))
    const { wrapper } = await mountAt('/devices/dk1')

    expect(wrapper.find('[data-test="access-info"]').text()).toContain('接入方式：MQTT')
    expect(wrapper.find('[data-test="protocol-differs"]').text()).toContain('产品设置为 HTTP')
    expect(wrapper.find('[data-test="via-gateway"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('renders tabs, info card and dialogs in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(deviceApi.get).mockResolvedValue(device({ gatewayKey: 'gw1', gatewayName: 'GW 1', onlineVia: 'gateway:gw1' }))
    const { wrapper } = await mountAt('/devices/dk1')

    const tabs = wrapper.findAll('.el-tabs__item').map((t) => t.text())
    expect(tabs).toEqual(expect.arrayContaining(['Latest values', 'History', 'Control', 'Shadow', 'Credentials', 'Firmware', 'Alarms']))
    const card = wrapper.find('.info-card').text()
    expect(card).toContain('Product: ')
    expect(card).toContain('Access: MQTT, Via gateway GW 1')
    expect(card).toContain('Last report: ')
    expect(card).toContain('Connection parameters')
    expect(wrapper.find('[data-test="via-gateway"]').text()).toBe('Via gateway')
    expect(wrapper.find('.assignment-panel').text()).toContain('Organization assignment')
    wrapper.findAll('button').find((b) => b.text() === 'Edit')!.trigger('click')
    await settle()
    expect(document.body.textContent).toContain('Edit device')
    wrapper.findAll('button').find((b) => b.text() === 'Reassign')!.trigger('click')
    await settle()
    expect(document.body.textContent).toContain('Reassign organization')
    wrapper.unmount()
  })

  it('shows the load failure result in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(deviceApi.get).mockRejectedValue(new Error('boom'))
    const { wrapper } = await mountAt('/devices/dk1')

    expect(wrapper.text()).toContain('Unable to load the device')
    expect(wrapper.text()).toContain('Back to device list')
    wrapper.unmount()
  })
})
