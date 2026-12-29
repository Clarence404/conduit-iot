/**
 * NodeOverview 组件测试（V0.6-A spec 3.3、4.2）：范围变化时重新加载、设备统计失败只让统计卡显示「—」、
 * 不显示告警卡时不请求告警、资产范围带 includeDescendants。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import NodeOverview from './NodeOverview.vue'
import { deviceStatsApi } from '@/api/deviceStats'
import { listAlarms } from '@/api/alarms'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/deviceStats', () => ({ deviceStatsApi: { get: vi.fn() } }))
vi.mock('@/api/alarms', () => ({ listAlarms: vi.fn() }))

describe('NodeOverview', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(deviceStatsApi.get).mockResolvedValue({ total: 9, enabled: 8, disabled: 1, retired: 0, online: 6, offline: 2 })
    vi.mocked(listAlarms).mockResolvedValue({ items: [], total: 4, page: 1, size: 1 })
  })

  it('reloads when the scope changes', async () => {
    const wrapper = mount(NodeOverview, { props: { scope: { siteCode: 's1' }, showAlarms: true }, global: { plugins: [ElementPlus] } })
    await settle()
    expect(deviceStatsApi.get).toHaveBeenCalledWith({ siteCode: 's1' })
    await wrapper.setProps({ scope: { assetCode: 'a1', includeDescendants: true } })
    await settle()
    expect(deviceStatsApi.get).toHaveBeenLastCalledWith({ assetCode: 'a1', includeDescendants: true })
    expect(listAlarms).toHaveBeenLastCalledWith({ state: 'ACTIVE', assetCode: 'a1', includeDescendants: true, size: 1 })
    expect(wrapper.find('[data-test="card-alarms"]').text()).toContain('4')
  })

  it('shows — on the stats cards when stats fail, the alarm card still works', async () => {
    vi.mocked(deviceStatsApi.get).mockRejectedValue(new Error('x'))
    const wrapper = mount(NodeOverview, { props: { scope: { siteCode: 's1' }, showAlarms: true }, global: { plugins: [ElementPlus] } })
    await settle()
    expect(wrapper.find('[data-test="card-total"]').text()).toContain('—')
    expect(wrapper.find('[data-test="card-online"]').text()).toContain('—')
    expect(wrapper.find('[data-test="card-alarms"]').text()).toContain('4')
    expect(wrapper.text()).toContain('设备统计加载失败')
  })

  it('shows the reason instead of promising a retry when the scope has too many devices', async () => {
    const detail = '范围内设备超过 200000 台，请缩小范围'
    vi.mocked(deviceStatsApi.get).mockRejectedValue(
      Object.assign(new Error('x'), { isAxiosError: true, response: { status: 400, data: { code: 'SCOPE_TOO_LARGE', detail } } }),
    )
    const wrapper = mount(NodeOverview, { props: { scope: { siteCode: 's1' }, showAlarms: true }, global: { plugins: [ElementPlus] } })
    await settle()
    expect(wrapper.text()).toContain(detail)
    expect(wrapper.text()).not.toContain('稍后自动重试')
  })

  it('does not request alarms when the alarm card is hidden', async () => {
    const wrapper = mount(NodeOverview, { props: { scope: { projectCode: 'p1' }, showAlarms: false }, global: { plugins: [ElementPlus] } })
    await settle()
    expect(listAlarms).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="card-alarms"]').exists()).toBe(false)
  })
})
