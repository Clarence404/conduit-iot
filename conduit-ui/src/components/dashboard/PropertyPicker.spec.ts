/**
 * PropertyPicker 组件测试（V0.6-A spec 5.6）：取所选设备所属产品（或直接给定产品）的物模型属性，可只列数值属性；
 * 单选时发出所选属性的物模型信息（单位、类型），供阈值与折线单位规则使用。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import PropertyPicker from './PropertyPicker.vue'
import { deviceApi } from '@/api/devices'
import { thingModelApi } from '@/api/thingModel'
import { clearPropertyCache } from '@/utils/deviceProperties'
import { settle } from '@/test/viewTestUtils'
import { deviceView, propertyView } from './dashboardTestData'

vi.mock('@/api/devices', () => ({ deviceApi: { get: vi.fn() } }))
vi.mock('@/api/thingModel', () => ({ thingModelApi: { list: vi.fn() } }))

interface Vm {
  options: { value: string; label: string }[]
}

describe('PropertyPicker', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    clearPropertyCache()
    vi.mocked(deviceApi.get).mockResolvedValue(deviceView('dk1', '一号'))
    vi.mocked(thingModelApi.list).mockResolvedValue([
      propertyView('pac', '交流功率', 'DOUBLE', 'kW'),
      propertyView('state', '状态', 'ENUM'),
    ])
  })

  it('loads the model of the selected device and emits the selected property meta', async () => {
    const w = mount(PropertyPicker, { props: { modelValue: 'pac', deviceKey: 'dk1' }, global: { plugins: [ElementPlus] } })
    await settle()
    expect(deviceApi.get).toHaveBeenCalledWith('dk1')
    expect(thingModelApi.list).toHaveBeenCalledWith('pk-inv')
    expect((w.vm as unknown as Vm).options.map((o) => o.value)).toEqual(['pac', 'state'])
    const meta = w.emitted('meta') as unknown[][]
    expect(meta[meta.length - 1][0]).toMatchObject({ identifier: 'pac', unit: 'kW' })
  })

  it('lists only numeric properties when asked and reuses the cached model', async () => {
    const w = mount(PropertyPicker, { props: { modelValue: null, productKey: 'pk-inv', numericOnly: true }, global: { plugins: [ElementPlus] } })
    await settle()
    expect((w.vm as unknown as Vm).options.map((o) => o.value)).toEqual(['pac'])
    mount(PropertyPicker, { props: { modelValue: null, productKey: 'pk-inv' }, global: { plugins: [ElementPlus] } })
    await settle()
    expect(thingModelApi.list).toHaveBeenCalledTimes(1)
  })
})
