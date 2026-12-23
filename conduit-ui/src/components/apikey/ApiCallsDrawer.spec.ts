/**
 * ApiCallsDrawer 组件测试（V0.7-A spec 11）：列时间、方法、路径、状态（2xx 成功色、4xx 警告色、5xx 危险色）、耗时、IP；
 * 状态筛选传 status；每页 20 条；我的密钥与本租户密钥走各自的接口；加载失败显示按错误码的中文文案与重试。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import ApiCallsDrawer from './ApiCallsDrawer.vue'
import { listMyApiKeyCalls, listTenantApiKeyCalls } from '@/api/apiKeys'
import { settle } from '@/test/viewTestUtils'
import { apiCall, apiKey, httpError } from '@/views/apiKeyTestData'
import { setLocale } from '@/i18n'

vi.mock('@/api/apiKeys', () => ({ listMyApiKeyCalls: vi.fn(), listTenantApiKeyCalls: vi.fn() }))

type Vm = { status: string; search(): Promise<void> }
const mounted: VueWrapper[] = []

async function mountDrawer(source: 'mine' | 'tenant' = 'mine') {
  const wrapper = mount(ApiCallsDrawer, {
    props: { modelValue: true, apiKey: apiKey({ id: 7 }), source },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  mounted.push(wrapper)
  await settle()
  return { wrapper, vm: wrapper.vm as unknown as Vm }
}

describe('ApiCallsDrawer', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    const page = {
      items: [
        apiCall(),
        apiCall({ id: 2, method: 'POST', path: '/api/v1/devices/dk1/commands', status: 403, durationMs: 3 }),
        apiCall({ id: 3, status: 503, durationMs: 40 }),
      ],
      total: 3, page: 1, size: 20,
    }
    vi.mocked(listMyApiKeyCalls).mockResolvedValue(page)
    vi.mocked(listTenantApiKeyCalls).mockResolvedValue(page)
  })
  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
  })

  it('lists calls 20 per page with colored status tags', async () => {
    const { wrapper } = await mountDrawer()
    expect(listMyApiKeyCalls).toHaveBeenCalledWith(7, { page: 1, size: 20 })
    const text = wrapper.find('.el-table__body').text()
    expect(text).toContain('GET')
    expect(text).toContain('POST')
    expect(text).toContain('/api/v1/devices/dk1/commands')
    expect(text).toContain('12 ms')
    expect(text).toContain('10.0.0.8')
    const tags = wrapper.findAll('[data-test="call-status"]')
    expect(tags.map((t) => t.text())).toEqual(['200', '403', '503'])
    expect(tags[0].classes()).toContain('el-tag--success')
    expect(tags[1].classes()).toContain('el-tag--warning')
    expect(tags[2].classes()).toContain('el-tag--danger')
  })

  it('filters by status class', async () => {
    const { vm } = await mountDrawer()
    vm.status = '4xx'
    await vm.search()
    expect(listMyApiKeyCalls).toHaveBeenLastCalledWith(7, { status: '4xx', page: 1, size: 20 })
  })

  it('uses the tenant endpoint for the all-keys tab', async () => {
    await mountDrawer('tenant')
    expect(listTenantApiKeyCalls).toHaveBeenCalledWith(7, { page: 1, size: 20 })
    expect(listMyApiKeyCalls).not.toHaveBeenCalled()
  })

  it('shows the mapped error with a retry button when loading fails', async () => {
    const toast = vi.spyOn(ElMessage, 'error')
    vi.mocked(listMyApiKeyCalls).mockRejectedValueOnce(httpError(500, { detail: 'raw english' }))
    const { wrapper } = await mountDrawer()
    expect(toast).toHaveBeenCalledWith('服务暂时不可用，请稍后重试')
    expect(wrapper.find('[data-test="calls-error"]').text()).toContain('服务暂时不可用，请稍后重试')
    expect(wrapper.text()).not.toContain('raw english')
    await wrapper.find('[data-test="retry"]').trigger('click')
    await settle()
    expect(listMyApiKeyCalls).toHaveBeenCalledTimes(2)
    expect(wrapper.find('.el-table__body').text()).toContain('/api/v1/devices')
  })

  it('renders in English', async () => {
    setLocale('en', { persist: false })
    await mountDrawer()
    const text = document.body.textContent ?? ''
    expect(text).toContain('Call log · ')
    expect(text).toContain('Duration')
  })
})
