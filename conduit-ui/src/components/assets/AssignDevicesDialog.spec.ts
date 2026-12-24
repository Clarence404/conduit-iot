/**
 * AssignDevicesDialog 组件测试（V0.6-A spec 3.4）：发送目标站点与可选资产、ASSIGNMENT_INVALID 的逐台错误以表格列出中文原因、
 * 成功后清除组织树缓存并通知父组件刷新树与表格。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import { AxiosError } from 'axios'
import { defineComponent } from 'vue'
import AssignDevicesDialog from './AssignDevicesDialog.vue'
import { deviceApi } from '@/api/devices'
import { invalidateOrgTree } from '@/utils/orgScope'
import type { DeviceView } from '@/api/types'
import { settle } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'

vi.mock('@/api/devices', () => ({ deviceApi: { assignBatch: vi.fn() } }))
vi.mock('@/utils/orgScope', async (orig) => ({ ...(await orig<typeof import('@/utils/orgScope')>()), invalidateOrgTree: vi.fn() }))

/** 组织树选择的替身：只记录参数、由测试发出 update:modelValue */
const OrgTreeSelectStub = defineComponent({
  name: 'OrgTreeSelect',
  props: { modelValue: { type: Object, default: null }, levels: { type: Array, default: () => [] }, site: { type: String, default: undefined } },
  emits: ['update:modelValue'],
  template: '<div class="ots-stub" />',
})

function device(deviceKey: string): DeviceView {
  return { deviceKey, name: `逆变器-${deviceKey}`, productKey: 'pk1', status: 'ENABLED', online: true, lastReportAt: null, createdAt: '' }
}

function httpError(status: number, data: Record<string, unknown>) {
  return new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
    status, data, statusText: '', headers: {}, config: {} as never,
  } as never)
}

function mountDialog() {
  return mount(AssignDevicesDialog, {
    props: { modelValue: true, devices: [device('dk1'), device('dk2')] },
    global: { plugins: [ElementPlus], stubs: { OrgTreeSelect: OrgTreeSelectStub } },
    attachTo: document.body,
  })
}

async function pick(wrapper: ReturnType<typeof mountDialog>, site: string, asset?: string) {
  const selects = wrapper.findAllComponents(OrgTreeSelectStub)
  selects[0]!.vm.$emit('update:modelValue', { type: 'SITE', code: site })
  await settle()
  if (asset) {
    const assetSelect = wrapper.findAllComponents(OrgTreeSelectStub)[1]!
    expect(assetSelect.props('site')).toBe(site)
    assetSelect.vm.$emit('update:modelValue', { type: 'ASSET', code: asset })
    await settle()
  }
}

function submit() {
  const btn = Array.from(document.body.querySelectorAll('button')).find((b) => b.textContent?.includes('确定调整'))!
  btn.click()
}

describe('AssignDevicesDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    document.body.innerHTML = ''
    vi.spyOn(ElMessage, 'success').mockReturnValue(undefined as never)
    vi.spyOn(ElMessage, 'error').mockReturnValue(undefined as never)
  })

  it('sendsSiteAndOptionalAsset', async () => {
    vi.mocked(deviceApi.assignBatch).mockResolvedValue({ changed: 2, unchanged: 0 })
    const wrapper = mountDialog()
    await settle()
    // 未选站点不提交
    submit()
    await settle()
    expect(deviceApi.assignBatch).not.toHaveBeenCalled()

    await pick(wrapper, 's2')
    submit()
    await settle()
    expect(deviceApi.assignBatch).toHaveBeenLastCalledWith({ deviceKeys: ['dk1', 'dk2'], siteCode: 's2', assetCode: null })

    await wrapper.setProps({ modelValue: true })
    await pick(wrapper, 's2', 'a2')
    submit()
    await settle()
    expect(deviceApi.assignBatch).toHaveBeenLastCalledWith({ deviceKeys: ['dk1', 'dk2'], siteCode: 's2', assetCode: 'a2' })
    wrapper.unmount()
  })

  it('clears the asset when the site changes', async () => {
    vi.mocked(deviceApi.assignBatch).mockResolvedValue({ changed: 2, unchanged: 0 })
    const wrapper = mountDialog()
    await settle()
    await pick(wrapper, 's2', 'a2')
    await pick(wrapper, 's3')
    submit()
    await settle()
    expect(deviceApi.assignBatch).toHaveBeenLastCalledWith({ deviceKeys: ['dk1', 'dk2'], siteCode: 's3', assetCode: null })
    wrapper.unmount()
  })

  it('showsPerDeviceErrors', async () => {
    vi.mocked(deviceApi.assignBatch).mockRejectedValue(
      httpError(400, {
        code: 'ASSIGNMENT_INVALID',
        detail: '部分设备不能调整',
        errors: [
          { deviceKey: 'dk1', code: 'DEVICE_RETIRED' },
          { deviceKey: 'dk2', code: 'DEVICE_NOT_FOUND' },
        ],
      }),
    )
    const wrapper = mountDialog()
    await settle()
    await pick(wrapper, 's2')
    submit()
    await settle()
    const table = document.body.querySelector('[data-test="assign-errors"]')!
    expect(table.textContent).toContain('逆变器-dk1')
    expect(table.textContent).toContain('设备已退役')
    expect(table.textContent).toContain('dk2')
    expect(table.textContent).toContain('设备不存在或无权调整')
    expect(document.body.textContent).toContain('没有任何设备被调整')
    expect(wrapper.emitted('assigned')).toBeUndefined()
    expect(invalidateOrgTree).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('shows other errors as a message', async () => {
    vi.mocked(deviceApi.assignBatch).mockRejectedValue(httpError(400, { code: 'ASSET_NOT_IN_SITE', detail: '资产不属于该站点' }))
    const wrapper = mountDialog()
    await settle()
    await pick(wrapper, 's2', 'a9')
    submit()
    await settle()
    expect(ElMessage.error).toHaveBeenCalledWith('资产不属于该站点')
    expect(document.body.querySelector('[data-test="assign-errors"]')).toBeNull()
    wrapper.unmount()
  })

  it('refreshesTreeAndTableAfterSuccess', async () => {
    vi.mocked(deviceApi.assignBatch).mockResolvedValue({ changed: 1, unchanged: 1 })
    const wrapper = mountDialog()
    await settle()
    await pick(wrapper, 's2')
    submit()
    await settle()
    expect(invalidateOrgTree).toHaveBeenCalledTimes(1)
    expect(wrapper.emitted('assigned')![0]).toEqual([{ changed: 1, unchanged: 1 }])
    expect(wrapper.emitted('update:modelValue')![0]).toEqual([false])
    expect(ElMessage.success).toHaveBeenCalledWith(expect.stringContaining('1 台未变化'))
    wrapper.unmount()
  })

  it('renders in English and relabels per-device reasons with the language', async () => {
    document.body.innerHTML = ''
    setLocale('en', { persist: false })
    vi.mocked(deviceApi.assignBatch).mockRejectedValue(httpError(400, { code: 'ASSIGNMENT_INVALID', detail: 'x', errors: [{ deviceKey: 'dk1', code: 'DEVICE_RETIRED' }] }))
    const wrapper = mount(AssignDevicesDialog, {
      props: { modelValue: true, devices: [{ ...device('dk1'), name: 'Inverter' }] },
      global: { plugins: [ElementPlus], stubs: { OrgTreeSelect: OrgTreeSelectStub } },
      attachTo: document.body,
    })
    await settle()
    await pick(wrapper, 's1')
    const btn = Array.from(document.body.querySelectorAll('button')).find((b) => b.textContent?.includes('Reassign'))!
    btn.click()
    await settle()
    expect(document.body.textContent).toContain('Reassign devices')
    expect(document.body.textContent).toContain('The device is retired')
    expect(document.body.textContent).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
    setLocale('zh-CN', { persist: false })
    await settle()
    expect(document.body.textContent).toContain('设备已退役')
    wrapper.unmount()
    document.body.innerHTML = ''
  })
})
