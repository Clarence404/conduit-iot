/**
 * DeviceStatusWidget 组件测试（V0.6-A spec 4.2、5.3、5.5）：在线 / 离线 / 停用三格，退役不计；Redis 不可用时在线、离线显示「—」；
 * 范围不存在或无权（400 ORGANIZATION_NOT_FOUND）显示「范围不存在或无权查看」；其他失败显示「加载失败，重试」；每轮刷新重查。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { AxiosError } from 'axios'
import DeviceStatusWidget from './DeviceStatusWidget.vue'
import WidgetChart from '../WidgetChart.vue'
import { deviceStatsApi } from '@/api/deviceStats'
import type { WidgetScope } from '@/api/dashboards'

vi.mock('@/utils/echarts', () => ({
  chartLocale: () => 'ZH',
  echarts: { init: vi.fn(() => ({ setOption: vi.fn(), dispose: vi.fn(), resize: vi.fn() })) },
}))
vi.mock('@/api/deviceStats', () => ({ deviceStatsApi: { get: vi.fn() } }))

function httpError(status: number, code: string) {
  return new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
    status, data: { code, detail: '失败' }, statusText: '', headers: {}, config: {} as never,
  } as never)
}

async function mountStatus(scope: WidgetScope = { type: 'SITE', code: 's1' }) {
  const w = mount(DeviceStatusWidget, {
    props: { config: { scope }, round: { n: 0, manual: false } },
    global: { plugins: [ElementPlus] },
  })
  await flushPromises()
  return w
}

describe('DeviceStatusWidget', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(deviceStatsApi.get).mockResolvedValue({ total: 10, enabled: 6, disabled: 2, retired: 2, online: 4, offline: 2 })
  })

  it('retiredNotCounted', async () => {
    const w = await mountStatus()
    expect(deviceStatsApi.get).toHaveBeenCalledWith({ siteCode: 's1' })
    expect(w.find('[data-test="online"]').text()).toContain('4')
    expect(w.find('[data-test="offline"]').text()).toContain('2')
    expect(w.find('[data-test="disabled"]').text()).toContain('2')
    expect(w.text()).not.toContain('退役')
    const option = w.findComponent(WidgetChart).props('option') as { series: { data: { value: number }[] }[] }
    expect(option.series[0].data.reduce((s, d) => s + d.value, 0)).toBe(8)
  })

  it('shows — for online and offline when Redis is down', async () => {
    vi.mocked(deviceStatsApi.get).mockResolvedValue({ total: 10, enabled: 6, disabled: 2, retired: 2, online: null, offline: null })
    const w = await mountStatus({ type: 'TENANT' })
    expect(deviceStatsApi.get).toHaveBeenCalledWith({})
    expect(w.find('[data-test="online"]').text()).toContain('—')
    expect(w.find('[data-test="offline"]').text()).toContain('—')
  })

  it('scopeNotFoundMessage', async () => {
    vi.mocked(deviceStatsApi.get).mockRejectedValue(httpError(400, 'ORGANIZATION_NOT_FOUND'))
    const w = await mountStatus()
    expect(w.text()).toContain('范围不存在或无权查看')
    expect(w.text()).not.toContain('加载失败')
  })

  it('shows 加载失败，重试 for other failures, never 0', async () => {
    vi.mocked(deviceStatsApi.get).mockRejectedValue(httpError(500, 'X'))
    const w = await mountStatus()
    expect(w.text()).toContain('加载失败，重试')
    expect(w.find('[data-test="online"]').exists()).toBe(false)
  })

  it('refetches on every refresh round', async () => {
    const w = await mountStatus()
    await w.setProps({ round: { n: 1, manual: false } })
    await flushPromises()
    expect(deviceStatsApi.get).toHaveBeenCalledTimes(2)
  })
})
