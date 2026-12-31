/**
 * SubDevicesPanel 组件测试（V0.4-D spec 9「子设备」标签）：列表列（名称与 Key、产品、在线、最后上报）、
 * 绑定入口只对可写身份显示、解绑前确认（说明设备会从该网关离线）并调用解绑接口、只读身份没有任何写按钮。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessageBox } from 'element-plus'
import SubDevicesPanel from './SubDevicesPanel.vue'
import BindSubDevicesDialog from './BindSubDevicesDialog.vue'
import { gatewayApi } from '@/api/gateway'
import { productApi } from '@/api/products'
import type { DeviceView } from '@/api/types'
import { setLocale } from '@/i18n'
import { createTestRouter, settle } from '@/test/viewTestUtils'

vi.mock('@/api/gateway', () => ({ gatewayApi: { list: vi.fn(), bind: vi.fn(), unbind: vi.fn() } }))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn() } }))
vi.mock('@/api/devices', () => ({ deviceApi: { list: vi.fn() } }))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') },
    ElMessage: { ...actual.ElMessage, success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

function dev(patch: Partial<DeviceView> = {}): DeviceView {
  return {
    deviceKey: 'm1',
    name: '1号楼 电表01',
    productKey: 'pk-meter',
    status: 'ENABLED',
    online: true,
    lastReportAt: Date.now() - 60_000,
    createdAt: '2026-12-01T00:00:00Z',
    gatewayKey: 'gw1',
    gatewayName: '1号网关',
    onlineVia: 'gateway:gw1',
    ...patch,
  }
}

const gateway = dev({ deviceKey: 'gw1', name: '1号网关', productKey: 'pk-gw', gatewayKey: null, gatewayName: null, onlineVia: 'direct' })

async function mountPanel(canManage = true) {
  const router = createTestRouter()
  await router.push('/devices/gw1?tab=subdevices')
  await router.isReady()
  const wrapper = mount(SubDevicesPanel, {
    props: { device: gateway, canManage },
    global: { plugins: [ElementPlus, router], stubs: { BindSubDevicesDialog: true } },
    attachTo: document.body,
  })
  await settle()
  return wrapper
}

function button(wrapper: ReturnType<typeof mount>, label: string) {
  return wrapper.findAll('button').find((b) => b.text() === label)
}

describe('SubDevicesPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(gatewayApi.list).mockResolvedValue({ items: [dev(), dev({ deviceKey: 'm2', name: '1号楼 电表02', online: false, onlineVia: null, lastReportAt: null })], total: 2, page: 1, size: 10 })
    vi.mocked(gatewayApi.unbind).mockResolvedValue({ unbound: 1 })
    vi.mocked(productApi.list).mockResolvedValue({
      items: [{ productKey: 'pk-meter', name: '三相电表', description: null, codec: 'standard-json', nodeType: 'DIRECT', protocol: 'MQTT', httpOfflineMinutes: 10, propertyCount: 1, deviceCount: 2, onlineCount: 1, createdAt: '2026-10-01T00:00:00Z' }],
      total: 1, page: 1, size: 100,
    })
  })

  it('lists sub-devices of the gateway with name, key, product, online state and last report', async () => {
    const wrapper = await mountPanel()

    expect(gatewayApi.list).toHaveBeenCalledWith('gw1', 1, 10)
    const rows = wrapper.findAll('.el-table__body tr')
    expect(rows).toHaveLength(2)
    expect(rows[0].text()).toContain('1号楼 电表01')
    expect(rows[0].text()).toContain('m1')
    expect(rows[0].text()).toContain('三相电表')
    expect(rows[0].text()).toContain('在线')
    expect(rows[1].text()).toContain('离线')
    wrapper.unmount()
  })

  it('shows an empty state with the bind entry when no sub-device is bound', async () => {
    vi.mocked(gatewayApi.list).mockResolvedValue({ items: [], total: 0, page: 1, size: 10 })
    const wrapper = await mountPanel()

    expect(wrapper.find('.el-empty').text()).toContain('还没有子设备')
    wrapper.unmount()
  })

  it('opens the bind dialog with the current count', async () => {
    const wrapper = await mountPanel()

    await button(wrapper, '绑定子设备')!.trigger('click')
    await settle()

    const dialog = wrapper.findComponent(BindSubDevicesDialog)
    expect(dialog.props('modelValue')).toBe(true)
    expect(dialog.props('gatewayKey')).toBe('gw1')
    expect(dialog.props('currentCount')).toBe(2)
    wrapper.unmount()
  })

  it('confirms before unbinding, explaining the device goes offline, then unbinds and reloads', async () => {
    const wrapper = await mountPanel()

    await button(wrapper, '解绑')!.trigger('click')
    await settle()

    expect(ElMessageBox.confirm).toHaveBeenCalledTimes(1)
    const text = vi.mocked(ElMessageBox.confirm).mock.calls[0][0] as string
    expect(text).toContain('离线')
    expect(text).toContain('1号楼 电表01')
    expect(gatewayApi.unbind).toHaveBeenCalledWith('gw1', ['m1'])
    expect(gatewayApi.list).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('does not unbind when the confirmation is cancelled', async () => {
    vi.mocked(ElMessageBox.confirm).mockRejectedValueOnce('cancel')
    const wrapper = await mountPanel()

    await button(wrapper, '解绑')!.trigger('click')
    await settle()

    expect(gatewayApi.unbind).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('hides every write button for read-only identities', async () => {
    const wrapper = await mountPanel(false)

    expect(button(wrapper, '绑定子设备')).toBeUndefined()
    expect(button(wrapper, '解绑')).toBeUndefined()
    expect(wrapper.find('.el-table__body').text()).toContain('1号楼 电表01')
    wrapper.unmount()
  })

  it('falls back to the previous page after unbinding the last row of a later page', async () => {
    vi.mocked(gatewayApi.list).mockImplementation(async (_gw, p) =>
      p === 2 ? (unbound ? { items: [], total: 10, page: 2, size: 10 } : { items: [dev({ deviceKey: 'm11', name: '末行' })], total: 11, page: 2, size: 10 })
        : { items: [dev({ deviceKey: 'm1' })], total: unbound ? 10 : 11, page: 1, size: 10 })
    let unbound = false
    vi.mocked(gatewayApi.unbind).mockImplementation(async () => { unbound = true; return { unbound: 1 } })
    const wrapper = await mountPanel()
    const vm = wrapper.vm as unknown as { page: number }
    await wrapper.find('.el-pagination .btn-next').trigger('click')
    await settle()
    expect(wrapper.find('.el-table__body').text()).toContain('末行')

    await button(wrapper, '解绑')!.trigger('click')
    await settle()

    expect(vi.mocked(gatewayApi.list).mock.calls.at(-1)![1]).toBe(1)
    expect(wrapper.find('.el-table__body').text()).toContain('1号楼 电表01')
    expect(vm).toBeTruthy()
    wrapper.unmount()
  })

  it('renders and confirms unbinding in English', async () => {
    setLocale('en', { persist: false })
    const wrapper = await mountPanel()
    expect(wrapper.find('.el-table__header').text()).toContain('Last report')
    expect(wrapper.text()).toContain('Sub-devices of this gateway')

    await button(wrapper, 'Unbind')!.trigger('click')
    await settle()

    const [message, title, options] = vi.mocked(ElMessageBox.confirm).mock.calls[0] as unknown as [string, string, { confirmButtonText: string }]
    expect(message).toContain('Unbind sub-device "1号楼 电表01" from gateway "1号网关"?')
    expect(title).toBe('Unbind sub-device')
    expect(options.confirmButtonText).toBe('Unbind')
    wrapper.unmount()
  })
})
