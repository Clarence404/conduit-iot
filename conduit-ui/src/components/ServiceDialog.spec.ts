/**
 * ServiceDialog 组件测试：新增与删除参数、满 16 个参数后不能再加、提交的数据结构与服务端 ServiceRequest 一致
 * （隐藏字段为 null、数值解析、标识与名称去空白）、编辑时按原标识调用修改接口、格式错误只提示不提交。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import ServiceDialog from './ServiceDialog.vue'
import { serviceApi } from '@/api/services'
import type { ServiceView } from '@/api/types'
import type { ServiceForm } from '@/utils/thingModel'

vi.mock('@/api/services', () => ({
  serviceApi: { list: vi.fn(), create: vi.fn(), update: vi.fn(), remove: vi.fn() },
}))

type Vm = {
  form: ServiceForm
  addParam(): void
  removeParam(index: number): void
  save(): Promise<void>
}

const existing: ServiceView = {
  identifier: 'setPowerLimit',
  name: '功率限制',
  description: '按额定功率的百分比截顶',
  timeoutSeconds: 15,
  createdAt: '2026-11-25T00:00:00Z',
  updatedAt: '2026-11-25T00:00:00Z',
  inputParams: [
    { identifier: 'percent', name: '百分比', dataType: 'INT', required: true, min: 0, max: 100, decimals: null, enumItems: null, unit: '%' },
  ],
}

function mountDialog(service: ServiceView | null = null) {
  const wrapper = mount(ServiceDialog, {
    props: { modelValue: false, productKey: 'pk1', service },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  return { wrapper, vm: wrapper.vm as unknown as Vm }
}

async function open(wrapper: ReturnType<typeof mountDialog>['wrapper']) {
  await wrapper.setProps({ modelValue: true })
}

describe('ServiceDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    document.body.innerHTML = ''
  })

  it('adds and removes params, and stops adding at 16', async () => {
    const { wrapper, vm } = mountDialog()
    await open(wrapper)
    expect(vm.form.inputParams).toHaveLength(0)
    expect(vm.form.timeoutSeconds).toBe(10)

    vm.addParam()
    vm.addParam()
    expect(vm.form.inputParams).toHaveLength(2)
    vm.form.inputParams[0].identifier = 'first'
    vm.form.inputParams[1].identifier = 'second'
    vm.removeParam(0)
    expect(vm.form.inputParams.map((p) => p.identifier)).toEqual(['second'])

    for (let i = 0; i < 20; i++) vm.addParam()
    expect(vm.form.inputParams).toHaveLength(16)
    await wrapper.vm.$nextTick()
    const add = document.querySelector('[data-test="add-param"]') as HTMLButtonElement
    expect(add.disabled).toBe(true)
    expect(document.body.textContent).toContain('最多 16 个参数')
    wrapper.unmount()
  })

  it('submits a body shaped like ServiceRequest', async () => {
    vi.mocked(serviceApi.create).mockResolvedValue({ ...existing, identifier: 'setValve' })
    const { wrapper, vm } = mountDialog()
    await open(wrapper)

    vm.form.identifier = ' setValve '
    vm.form.name = ' 阀门控制 '
    vm.form.timeoutSeconds = 20
    vm.addParam()
    Object.assign(vm.form.inputParams[0], { identifier: 'open', name: '开阀', dataType: 'BOOL', required: true, minValue: '5' })
    vm.addParam()
    Object.assign(vm.form.inputParams[1], {
      identifier: 'percent',
      name: '开度',
      dataType: 'DOUBLE',
      required: false,
      unit: '%',
      minValue: '0',
      maxValue: '100',
      decimals: '1',
    })
    vm.addParam()
    Object.assign(vm.form.inputParams[2], {
      identifier: 'mode',
      name: '模式',
      dataType: 'ENUM',
      enumItems: [
        { value: '0', label: '自动' },
        { value: '1', label: '手动' },
      ],
    })
    await vm.save()

    expect(serviceApi.create).toHaveBeenCalledWith('pk1', {
      identifier: 'setValve',
      name: '阀门控制',
      description: null,
      timeoutSeconds: 20,
      inputParams: [
        { identifier: 'open', name: '开阀', dataType: 'BOOL', required: true, unit: null, min: null, max: null, decimals: null, enumItems: null },
        { identifier: 'percent', name: '开度', dataType: 'DOUBLE', required: false, unit: '%', min: 0, max: 100, decimals: 1, enumItems: null },
        {
          identifier: 'mode',
          name: '模式',
          dataType: 'ENUM',
          required: true,
          unit: null,
          min: null,
          max: null,
          decimals: null,
          enumItems: [
            { value: 0, label: '自动' },
            { value: 1, label: '手动' },
          ],
        },
      ],
    })
    expect(wrapper.emitted('saved')).toHaveLength(1)
    wrapper.unmount()
  })

  it('edits by the original identifier', async () => {
    vi.mocked(serviceApi.update).mockResolvedValue(existing)
    const { wrapper, vm } = mountDialog(existing)
    await open(wrapper)

    expect(vm.form.identifier).toBe('setPowerLimit')
    expect(vm.form.inputParams[0]).toMatchObject({ identifier: 'percent', minValue: '0', maxValue: '100', unit: '%' })
    vm.form.name = '功率限制（新）'
    await vm.save()

    expect(serviceApi.update).toHaveBeenCalledWith(
      'pk1',
      'setPowerLimit',
      expect.objectContaining({ identifier: 'setPowerLimit', name: '功率限制（新）', timeoutSeconds: 15 }),
    )
    wrapper.unmount()
  })

  it('does not submit a malformed number', async () => {
    const { wrapper, vm } = mountDialog()
    await open(wrapper)

    vm.form.identifier = 'setPowerLimit'
    vm.form.name = '功率限制'
    vm.addParam()
    Object.assign(vm.form.inputParams[0], { identifier: 'percent', name: '百分比', dataType: 'INT', minValue: 'abc' })
    await vm.save()

    expect(serviceApi.create).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})
