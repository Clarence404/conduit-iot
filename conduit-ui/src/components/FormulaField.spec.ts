/**
 * FormulaField 组件测试：只列出可用测点并可插入；停顿后自动试算，显示结果、算不出与公式错误。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import FormulaField from './FormulaField.vue'
import { thingModelApi } from '@/api/thingModel'
import type { PropertyView } from '@/api/types'

vi.mock('@/api/thingModel', () => ({ thingModelApi: { previewFormula: vi.fn() } }))
vi.mock('@/api/devices', () => ({
  deviceApi: { list: vi.fn().mockResolvedValue({ items: [{ deviceKey: 'd1', name: '电表' }], total: 1, page: 1, size: 20 }) },
}))

function property(identifier: string, more: Partial<PropertyView> = {}): PropertyView {
  return {
    identifier, name: identifier, dataType: 'DOUBLE', unit: null, minValue: null, maxValue: null, decimals: null,
    enumItems: null, description: null, writable: false, createdAt: '', updatedAt: '', ...more,
  }
}

async function mountField(modelValue: string) {
  const wrapper = mount(FormulaField, {
    props: {
      productKey: 'pk', identifier: 'total', decimals: '1', editing: false, modelValue,
      'onUpdate:modelValue': (v: string) => wrapper.setProps({ modelValue: v }),
      properties: [property('Ia'), property('Ib'), property('note', { dataType: 'TEXT' }), property('sum', { expression: 'Ia * 2' }), property('total', { expression: 'Ia' })],
    },
    global: { plugins: [ElementPlus] },
  })
  await flushPromises()
  await vi.advanceTimersByTimeAsync(500)
  await flushPromises()
  return wrapper
}

describe('FormulaField', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.mocked(thingModelApi.previewFormula).mockReset()
  })
  afterEach(() => vi.useRealTimers())

  it('offers only numeric properties reported by the device, and inserts them', async () => {
    const wrapper = await mountField('')
    expect(wrapper.findAll('.chips button').map((b) => b.text())).toEqual(['Ia', 'Ib'])
    expect(thingModelApi.previewFormula).not.toHaveBeenCalled()
    await wrapper.findAll('.chips button')[0].trigger('click')
    expect(wrapper.emitted('update:modelValue')?.[0]).toEqual(['Ia'])
  })

  it('previews with the latest report of the first device', async () => {
    vi.mocked(thingModelApi.previewFormula).mockResolvedValue({ value: 5.5, ts: 1, inputs: [{ identifier: 'Ia', value: 2 }, { identifier: 'Ib', value: 3.5 }] })
    const wrapper = await mountField('Ia + Ib')
    expect(thingModelApi.previewFormula).toHaveBeenLastCalledWith('pk', { expression: 'Ia + Ib', decimals: 1, deviceKey: 'd1' })
    expect(wrapper.find('[data-test="preview"]').text()).toContain('结果：5.5')
  })

  it('says why there is no result, never showing 0', async () => {
    vi.mocked(thingModelApi.previewFormula).mockResolvedValue({ value: null, ts: 1, inputs: [{ identifier: 'Ia', value: null }] })
    const wrapper = await mountField('Ia')
    expect(wrapper.find('[data-test="preview"]').text()).toContain('算不出')
  })

  it('shows the error of the formula in place', async () => {
    const detail = '公式第 4 个字符「*」有误'
    vi.mocked(thingModelApi.previewFormula).mockRejectedValue(Object.assign(new Error('x'), { isAxiosError: true, response: { status: 400, data: { code: 'INVALID_PROPERTY', detail } } }))
    const wrapper = await mountField('Ia ** 2')
    expect(wrapper.find('[data-test="formula-error"]').text()).toBe(detail)
  })
})
