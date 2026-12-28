/** 平台首页组件测试：指标卡、系统状态（正常 / 注意 / 读不到）、需要关注的租户、租户概况与跳转、加载失败可重试、英文界面 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import PlatformHomeView from './PlatformHomeView.vue'
import WidgetChart from '@/components/dashboard/WidgetChart.vue'
import { platformApi, type PlatformStatus } from '@/api/platform'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'

vi.mock('@/api/platform', () => ({ platformApi: { status: vi.fn() } }))
vi.mock('@/utils/echarts', () => ({ chartLocale: () => 'ZH', echarts: { init: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn() }) } }))

const NOW = Date.UTC(2026, 11, 28, 4, 30, 0)

function status(patch: Partial<PlatformStatus> = {}): PlatformStatus {
  return {
    totals: { tenants: 5, activeTenants: 4, devices: 50180, enabledDevices: 50000, online: 25000, ingestTps: 1879.6, peakTps: 35500 },
    health: { streams: 16, runningStreams: 16, lagMs: 120, rollupPending: 0, failingPushes: 0 },
    attention: [
      { code: 'huadong', name: '华东电力运维', reason: 'CRITICAL_ALARMS', count: 2 },
      { code: 'default', name: '默认租户', reason: 'DEVICES_OFFLINE', count: 25001 },
      { code: 'demo', name: '配置导入演示', reason: 'NO_DEVICES', count: 0 },
    ],
    tenants: [
      { code: 'default', name: '默认租户', active: true, deviceCount: 50111, enabledCount: 50100, onlineCount: 25110, uplinkToday: 546897, activeAlarms: 0, criticalAlarms: 0 },
      { code: 'old', name: '旧租户', active: false, deviceCount: 3, enabledCount: 3, onlineCount: 0, uplinkToday: null, activeAlarms: 1, criticalAlarms: 1 },
    ],
    uplink: { hours: [{ at: NOW - 3_600_000, count: null }, { at: NOW, count: 546897 }], today: 546897, todayDone: null, yesterdaySameTime: null },
    deadLastHour: 0,
    ...patch,
  }
}

async function mountView() {
  const pinia = createTestPinia({ username: 'sysadmin', role: 'PLATFORM_ADMIN', tenantCode: null, tenantName: null })
  const router = createTestRouter()
  await router.push('/home')
  await router.isReady()
  const wrapper = mount(PlatformHomeView, { global: { plugins: [pinia, router, ElementPlus] }, attachTo: document.body })
  await settle()
  return { wrapper, router }
}
type W = Awaited<ReturnType<typeof mountView>>['wrapper']
const block = (w: W, name: string) => w.find(`[data-test="${name}"]`)

describe('PlatformHomeView', () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval'] })
    Object.defineProperty(document, 'hidden', { configurable: true, get: () => false })
    vi.clearAllMocks()
    vi.mocked(platformApi.status).mockResolvedValue(status())
  })
  afterEach(() => vi.useRealTimers())

  it('shows the tiles with thousands separators', async () => {
    const { wrapper } = await mountView()
    expect(block(wrapper, 'tile-tenants').text()).toMatch(/5[\s\S]*启用 4 · 停用 1/)
    expect(block(wrapper, 'tile-online').text()).toMatch(/25,000[\s\S]*共 50,000 台启用 · 50%/)
    expect(block(wrapper, 'tile-ingest').text()).toMatch(/1,879\.6[\s\S]*24 小时最高 35,500/)
    expect(block(wrapper, 'tile-uplink').text()).toMatch(/546,897[\s\S]*昨日数据完整后显示比较/)
    expect(block(wrapper, 'tile-dead').text()).toContain('0')
    const option = wrapper.findComponent(WidgetChart).props('option') as { series: { data: unknown[] }[] }
    expect(option.series[0].data).toEqual([null, 546897])
    wrapper.unmount()
  })

  it('tells normal, needs-checking and unknown apart', async () => {
    const { wrapper } = await mountView()
    expect(block(wrapper, 'health-rules').text()).toMatch(/16 \/ 16 条流在处理[\s\S]*正常/)
    expect(block(wrapper, 'health-lag').text()).toMatch(/最多落后 0\.1 秒[\s\S]*正常/)
    expect(block(wrapper, 'health-rollup').text()).toMatch(/已全部算好[\s\S]*正常/)
    wrapper.unmount()

    vi.mocked(platformApi.status).mockResolvedValue(status({ health: { streams: 16, runningStreams: 14, lagMs: null, rollupPending: 3, failingPushes: 1 } }))
    const bad = await mountView()
    expect(block(bad.wrapper, 'health-rules').text()).toMatch(/14 \/ 16[\s\S]*注意/)
    expect(block(bad.wrapper, 'health-lag').text()).toContain('未知')
    expect(block(bad.wrapper, 'health-rollup').text()).toMatch(/还有 3 天没算好[\s\S]*注意/)
    expect(block(bad.wrapper, 'health-push').text()).toMatch(/1 个地址连续失败[\s\S]*注意/)
    bad.wrapper.unmount()
  })

  it('lists tenants needing attention and opens the tenant page filtered', async () => {
    const { wrapper, router } = await mountView()
    expect(block(wrapper, 'attention').text()).toMatch(/华东电力运维[\s\S]*紧急告警 2 条[\s\S]*25,001 台设备离线[\s\S]*还没有设备/)
    const rows = block(wrapper, 'tenants').findAll('tbody tr')
    expect(rows[0].text()).toMatch(/默认租户[\s\S]*25,110 \/ 50,100[\s\S]*546,897/)
    expect(rows[1].text()).toMatch(/旧租户[\s\S]*已停用[\s\S]*—/)

    await rows[0].trigger('click')
    await settle()
    expect(router.currentRoute.value.fullPath).toBe('/tenants?keyword=default')
    await router.push('/home')
    await block(wrapper, 'attention').find('.row').trigger('click')
    await settle()
    expect(router.currentRoute.value.query.keyword).toBe('huadong')
    wrapper.unmount()
  })

  it('shows unknown values as — and can retry after a failure', async () => {
    vi.mocked(platformApi.status).mockRejectedValueOnce(new Error('down'))
    const { wrapper } = await mountView()
    expect(block(wrapper, 'health').find('[data-test="failed"]').exists()).toBe(true)
    vi.mocked(platformApi.status).mockResolvedValue(status({ uplink: null, deadLastHour: null, totals: { ...status().totals, online: null, ingestTps: null } }))
    await block(wrapper, 'health').find('button').trigger('click')
    await settle()
    for (const name of ['tile-online', 'tile-ingest', 'tile-uplink', 'tile-dead']) expect(block(wrapper, name).find('.tile-value').text(), name).toBe('—')
    expect(block(wrapper, 'tile-online').text()).toContain('在线状态暂不可用')
    wrapper.unmount()
  })

  it('refreshes every 30 seconds and stops on unmount', async () => {
    const { wrapper } = await mountView()
    await vi.advanceTimersByTimeAsync(30_000)
    expect(platformApi.status).toHaveBeenCalledTimes(2)
    wrapper.unmount()
    await vi.advanceTimersByTimeAsync(90_000)
    expect(platformApi.status).toHaveBeenCalledTimes(2)
  })

  it('has no Chinese in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(platformApi.status).mockResolvedValue(status({ attention: [], tenants: [] }))
    const { wrapper } = await mountView()
    expect(wrapper.text()).not.toMatch(/[\u4e00-\u9fff]/)
    wrapper.unmount()
  })
})
