/**
 * DevicePicker 组件测试（V0.6-A spec 5.6）：选项只来自设备列表接口（按名称排序、按产品与关键字筛选，服务端按调用者范围过滤），
 * 不允许手填设备 Key；已选但不在本页结果里的设备仍按名称显示。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import DevicePicker from './DevicePicker.vue'
import { deviceApi } from '@/api/devices'
import { productApi } from '@/api/products'
import { settle } from '@/test/viewTestUtils'
import { deviceView, page } from './dashboardTestData'

vi.mock('@/api/devices', () => ({ deviceApi: { list: vi.fn(), get: vi.fn() } }))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn() } }))

interface Vm {
  options: { value: string; label: string }[]
  search(q: string): Promise<void>
  productFilter: string
}

describe('DevicePicker', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(deviceApi.list).mockResolvedValue(page([deviceView('dk1', '一号逆变器'), deviceView('dk2', '二号逆变器')]) as never)
    vi.mocked(productApi.list).mockResolvedValue(page([{ productKey: 'pk-inv', name: '光伏逆变器' }]) as never)
  })

  it('lists only devices returned by the device list API, sorted by name', async () => {
    const w = mount(DevicePicker, { props: { modelValue: null }, global: { plugins: [ElementPlus] } })
    await settle()
    expect(deviceApi.list).toHaveBeenCalledWith({ page: 1, size: 20, sort: 'name' })
    const vm = w.vm as unknown as Vm
    expect(vm.options.map((o) => o.value)).toEqual(['dk1', 'dk2'])
    expect(w.findComponent({ name: 'ElSelect' }).props('allowCreate')).toBe(false)

    await vm.search('二号')
    expect(deviceApi.list).toHaveBeenLastCalledWith({ page: 1, size: 20, sort: 'name', keyword: '二号' })
  })

  it('filters by a fixed product and keeps selected devices labelled', async () => {
    vi.mocked(deviceApi.get).mockResolvedValue(deviceView('dk9', '九号逆变器'))
    const w = mount(DevicePicker, { props: { modelValue: ['dk9'], multiple: true, productKey: 'pk-inv' }, global: { plugins: [ElementPlus] } })
    await settle()
    expect(deviceApi.list).toHaveBeenCalledWith({ page: 1, size: 20, sort: 'name', productKey: 'pk-inv' })
    const vm = w.vm as unknown as Vm
    expect(vm.options.find((o) => o.value === 'dk9')?.label).toContain('九号逆变器')
  })
})
