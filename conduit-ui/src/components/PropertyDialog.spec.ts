/**
 * PropertyDialog 组件测试：「可写」开关随表单提交 writable；编辑时按已有属性回填。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import PropertyDialog from './PropertyDialog.vue'
import { thingModelApi } from '@/api/thingModel'
import type { PropertyView } from '@/api/types'
import { createTestPinia, settle } from '@/test/viewTestUtils'

vi.mock('@/api/thingModel', () => ({ thingModelApi: { create: vi.fn(), update: vi.fn(), previewFormula: vi.fn() } }))
vi.mock('@/api/devices', () => ({ deviceApi: { list: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 20 }) } }))

const existing: PropertyView = {
  identifier: 'valve',
  name: '阀门',
  dataType: 'BOOL',
  unit: null,
  minValue: null,
  maxValue: null,
  decimals: null,
  enumItems: null,
  description: null,
  writable: true,
  createdAt: '',
  updatedAt: '',
}

async function mountDialog(property: PropertyView | null) {
  const wrapper = mount(PropertyDialog, {
    props: { productKey: 'pk1', property, modelValue: false },
    global: { plugins: [createTestPinia(), ElementPlus] },
    attachTo: document.body,
  })
  await wrapper.setProps({ modelValue: true })
  await settle()
  return wrapper
}

describe('PropertyDialog writable switch', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    document.body.innerHTML = ''
  })

  it('submits writable=true after turning the switch on for a new property', async () => {
    vi.mocked(thingModelApi.create).mockResolvedValue(existing)
    const wrapper = await mountDialog(null)
    const vm = wrapper.vm as unknown as { form: { identifier: string; name: string; writable: boolean } }
    expect(vm.form.writable).toBe(false)

    vm.form.identifier = 'powerLimit'
    vm.form.name = '有功限值'
    await settle()
    const sw = wrapper.findComponent({ name: 'ElSwitch' })
    expect(sw.exists()).toBe(true)
    sw.vm.$emit('update:modelValue', true)
    await settle()
    const save = Array.from(document.body.querySelectorAll('button')).find((b) => b.textContent?.trim() === '保存')!
    save.click()
    await settle()

    expect(thingModelApi.create).toHaveBeenCalledWith('pk1', expect.objectContaining({ identifier: 'powerLimit', writable: true }))
    wrapper.unmount()
  })

  it('pre-fills the switch from an existing property', async () => {
    const wrapper = await mountDialog(existing)
    const sw = wrapper.findComponent({ name: 'ElSwitch' })
    expect(sw.props('modelValue')).toBe(true)
    wrapper.unmount()
  })
})

describe('PropertyDialog computed property', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    document.body.innerHTML = ''
  })

  const save = () => Array.from(document.body.querySelectorAll('button')).find((b) => b.textContent?.trim() === '保存')!.click()

  it('requires a formula and submits it as a read-only DOUBLE', async () => {
    vi.mocked(thingModelApi.create).mockResolvedValue(existing)
    const wrapper = await mountDialog(null)
    const vm = wrapper.vm as unknown as { form: { identifier: string; name: string; dataType: string; writable: boolean; computed: boolean; expression: string }; onSourceChange: () => void }
    Object.assign(vm.form, { identifier: 'total', name: '合计', dataType: 'INT', writable: true, computed: true })
    vm.onSourceChange()
    await settle()
    save()
    await settle()
    expect(thingModelApi.create).not.toHaveBeenCalled()

    vm.form.expression = ' Ia + Ib '
    await settle()
    save()
    await settle()
    expect(thingModelApi.create).toHaveBeenCalledWith('pk1', expect.objectContaining({ dataType: 'DOUBLE', writable: false, expression: 'Ia + Ib' }))
    wrapper.unmount()
  })

  it('cannot change the source of an existing property', async () => {
    const wrapper = await mountDialog({ ...existing, dataType: 'DOUBLE', writable: false, expression: 'Ia * 2' })
    expect(wrapper.findComponent({ name: 'ElRadioGroup' }).props('disabled')).toBe(true)
    expect(document.body.querySelector<HTMLTextAreaElement>('[data-test="formula"] textarea, textarea[data-test="formula"]')?.value).toBe('Ia * 2')
    wrapper.unmount()
  })
})
