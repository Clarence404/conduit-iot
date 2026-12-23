/** RetireDeviceDialog 组件测试（V0.4-B spec 7「退役」）：输入的 deviceKey 不一致时确认按钮禁用、不可撤销的说明文案、确认后调用退役接口。 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import RetireDeviceDialog from './RetireDeviceDialog.vue'
import { deviceApi } from '@/api/devices'
import type { DeviceView } from '@/api/types'
import { setLocale } from '@/i18n'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/devices', () => ({ deviceApi: { retire: vi.fn() } }))

const retired: DeviceView = {
  deviceKey: 'dk1',
  name: '1号逆变器',
  productKey: 'pk1',
  status: 'RETIRED',
  online: false,
  lastReportAt: null,
  createdAt: '2026-12-01T00:00:00Z',
  secretUpdatedAt: '2026-12-01T00:00:00Z',
  activeRotation: null,
}

async function mountDialog() {
  const wrapper = mount(RetireDeviceDialog, {
    props: { modelValue: true, deviceKey: 'dk1', deviceName: '1号逆变器' },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return wrapper
}

describe('RetireDeviceDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(deviceApi.retire).mockResolvedValue(retired)
  })
  afterEach(() => {
    document.body.innerHTML = ''
  })

  it('explains that retiring cannot be undone and keeps records', async () => {
    const wrapper = await mountDialog()
    expect(document.body.textContent).toContain('不可撤销；设备将无法接入，记录与历史数据保留')
    wrapper.unmount()
  })

  it('enables the confirm button only when the typed deviceKey matches', async () => {
    const wrapper = await mountDialog()
    const confirm = () => wrapper.find('[data-test="retire-confirm"]')
    expect(confirm().attributes('disabled')).toBeDefined()

    await wrapper.find('[data-test="retire-input"] input').setValue('dk')
    expect(confirm().attributes('disabled')).toBeDefined()

    await wrapper.find('[data-test="retire-input"] input').setValue('dk1')
    expect(confirm().attributes('disabled')).toBeUndefined()

    await confirm().trigger('click')
    await settle()
    expect(deviceApi.retire).toHaveBeenCalledWith('dk1')
    expect(wrapper.emitted('retired')?.[0]).toEqual([retired])
    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual([false])
    wrapper.unmount()
  })

  it('renders in English', async () => {
    setLocale('en', { persist: false })
    const wrapper = await mountDialog()
    expect(document.body.querySelector('.el-dialog__title')!.textContent).toBe('Retire device')
    expect(document.body.textContent).toContain('This cannot be undone')
    expect(document.body.textContent).toContain('Type the device key dk1 to confirm')
    expect(wrapper.find('[data-test="retire-confirm"]').text()).toBe('Retire')
    wrapper.unmount()
  })
})
