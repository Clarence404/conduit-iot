/**
 * BindSubDevicesDialog 组件测试（V0.4-D spec 9「绑定子设备」）：只列直连产品的未绑定设备并可按产品 / 关键字筛选、
 * 多选后调用绑定接口；选中数超过网关剩余容量（200 - 已绑定）时给出提示并禁止提交。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import BindSubDevicesDialog from './BindSubDevicesDialog.vue'
import { gatewayApi } from '@/api/gateway'
import { deviceApi } from '@/api/devices'
import { productApi } from '@/api/products'
import type { DeviceView } from '@/api/types'
import { setLocale } from '@/i18n'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/gateway', () => ({ gatewayApi: { list: vi.fn(), bind: vi.fn(), unbind: vi.fn() } }))
vi.mock('@/api/devices', () => ({ deviceApi: { list: vi.fn() } }))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn() } }))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessage: { ...actual.ElMessage, success: vi.fn(), error: vi.fn(), warning: vi.fn() } }
})

function dev(key: string, productKey = 'pk-meter'): DeviceView {
  return { deviceKey: key, name: `电表-${key}`, productKey, status: 'ENABLED', online: false, lastReportAt: null, createdAt: '2026-12-01T00:00:00Z', gatewayKey: null, gatewayName: null }
}

async function mountDialog(currentCount = 0) {
  const wrapper = mount(BindSubDevicesDialog, {
    props: { modelValue: true, gatewayKey: 'gw1', currentCount },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return wrapper
}

/** 对话框内容被传送到 body，从 document 查找 */
function rowChecks(): HTMLInputElement[] {
  return [...document.body.querySelectorAll<HTMLInputElement>('.el-table__body .el-checkbox__original')]
}

function submitButton(): HTMLButtonElement {
  return [...document.body.querySelectorAll<HTMLButtonElement>('.el-dialog__footer button')].find((b) => b.textContent?.includes('绑定'))!
}

describe('BindSubDevicesDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    document.body.innerHTML = ''
    vi.mocked(productApi.list).mockResolvedValue({
      items: [
        { productKey: 'pk-meter', name: '三相电表', description: null, codec: 'standard-json', nodeType: 'DIRECT', protocol: 'MQTT', httpOfflineMinutes: 10, propertyCount: 1, deviceCount: 3, onlineCount: 0, createdAt: '2026-10-01T00:00:00Z' },
        { productKey: 'pk-gw', name: '配电房网关', description: null, codec: 'standard-json', nodeType: 'GATEWAY', protocol: 'MQTT', httpOfflineMinutes: 10, propertyCount: 0, deviceCount: 1, onlineCount: 0, createdAt: '2026-10-01T00:00:00Z' },
      ],
      total: 2, page: 1, size: 100,
    })
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [dev('m1'), dev('m2'), dev('m3')], total: 3, page: 1, size: 10 })
    vi.mocked(gatewayApi.bind).mockResolvedValue({ bound: 2 })
  })

  it('lists only unbound devices and offers only non-gateway products in the filter', async () => {
    const wrapper = await mountDialog()

    expect(deviceApi.list).toHaveBeenCalledWith(expect.objectContaining({ access: 'DIRECT', page: 1, size: 10 }))
    expect(rowChecks()).toHaveLength(3)
    expect(wrapper.vm.$el).toBeTruthy()
    const options = (wrapper.vm as unknown as { productOptions: { productKey: string }[] }).productOptions
    expect(options.map((p) => p.productKey)).toEqual(['pk-meter'])
    wrapper.unmount()
  })

  it('filters by product and keyword when searching', async () => {
    const wrapper = await mountDialog()
    const vm = wrapper.vm as unknown as { filters: { productKey: string; keyword: string }; search: () => Promise<void> }

    vm.filters.productKey = 'pk-meter'
    vm.filters.keyword = '电表'
    await vm.search()
    await settle()

    expect(deviceApi.list).toHaveBeenLastCalledWith(expect.objectContaining({ productKey: 'pk-meter', keyword: '电表', access: 'DIRECT', page: 1 }))
    wrapper.unmount()
  })

  it('binds the selected devices and emits bound', async () => {
    const wrapper = await mountDialog()

    const checks = rowChecks()
    checks[0].click()
    checks[2].click()
    await settle()
    expect(document.body.textContent).toContain('已选 2 台')
    submitButton().click()
    await settle()

    expect(gatewayApi.bind).toHaveBeenCalledWith('gw1', ['m1', 'm3'])
    expect(wrapper.emitted('bound')).toHaveLength(1)
    expect(wrapper.emitted('update:modelValue')?.[0]).toEqual([false])
    wrapper.unmount()
  })

  it('blocks submit with a message when the selection exceeds the remaining capacity', async () => {
    const wrapper = await mountDialog(199)

    const checks = rowChecks()
    checks[0].click()
    checks[1].click()
    await settle()

    expect(document.body.textContent).toContain('还可再绑 1 台')
    expect(submitButton().disabled).toBe(true)
    submitButton().click()
    await settle()
    expect(gatewayApi.bind).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('starts with an empty selection when reopened after a successful bind', async () => {
    const wrapper = await mountDialog()
    rowChecks()[0].click()
    await settle()
    submitButton().click()
    await settle()
    expect(gatewayApi.bind).toHaveBeenCalledTimes(1)

    await wrapper.setProps({ modelValue: false })
    await settle()
    await wrapper.setProps({ modelValue: true })
    await settle()

    expect(document.body.textContent).toContain('已选 0 台')
    expect(rowChecks().every((c) => !c.checked)).toBe(true)
    expect(submitButton().disabled).toBe(true)
    wrapper.unmount()
  })

  it('renders in English', async () => {
    setLocale('en', { persist: false })
    const wrapper = await mountDialog(3)
    expect(document.body.querySelector('.el-dialog__title')!.textContent).toBe('Bind sub-devices')
    expect(document.body.textContent).toContain('0 selected; 3 already bound to this gateway, 197 more allowed (limit 200).')
    expect([...document.body.querySelectorAll('.el-dialog__footer button')].map((b) => b.textContent?.trim())).toEqual(['Cancel', 'Bind'])
    wrapper.unmount()
  })
})
