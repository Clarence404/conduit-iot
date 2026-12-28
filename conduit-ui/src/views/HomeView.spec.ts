/** 首页组件测试：指标卡、趋势、待处理告警、需要关注的设备、站点与产品；缺数据不画成 0；单块失败不影响其他；按权限显示 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import HomeView from './HomeView.vue'
import WidgetChart from '@/components/dashboard/WidgetChart.vue'
import { overviewApi, type HomeActivity, type HomeStatus } from '@/api/overview'
import type { AlarmView } from '@/api/alarms'
import type { OverviewView, Role } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { useAuthStore } from '@/stores/auth'
import { setLocale } from '@/i18n'

vi.mock('@/api/overview', () => ({ overviewApi: { get: vi.fn(), status: vi.fn(), activity: vi.fn() } }))
vi.mock('@/utils/echarts', () => ({ chartLocale: () => 'ZH', echarts: { init: () => ({ setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn() }) } }))

const NOW = Date.UTC(2026, 11, 28, 4, 30, 0)
const HOUR = 3_600_000

function overview(patch: Partial<OverviewView> = {}): OverviewView {
  return {
    productCount: 2, propertyCount: 15, deviceCount: 200, enabledCount: 198, disabledCount: 2, onlineCount: 99,
    deadLastHour: { total: 4, byReason: { FIELD_REJECTED: 3, PROCESSING_ERROR: 1 } },
    recentDevices: [],
    products: [{ productKey: 'pk1', name: '三相电表（演示）', deviceCount: 200, onlineCount: 100 }],
    ...patch,
  }
}

const alarm = { id: 7, ruleName: '绕组温度过高', severity: 'CRITICAL', deviceKey: 'dk1', deviceName: '1号变压器', openedAt: new Date(NOW - 600_000).toISOString() } as AlarmView

function status(patch: Partial<HomeStatus> = {}): HomeStatus {
  return {
    alarms: { critical: 1, major: 2, minor: 3, mine: 2, top: [alarm] },
    attention: [
      { deviceKey: 'dk2', name: '北区气象站', productName: '气象站', reason: 'OFFLINE', since: NOW - 3 * HOUR, count: null },
      { deviceKey: 'dk3', name: '新装电表', productName: '电表', reason: 'NEVER_REPORTED', since: null, count: null },
      { deviceKey: 'dk4', name: '2号变压器', productName: '变压器', reason: 'FREQUENT_ALARMS', since: null, count: 4 },
    ],
    sites: [{ siteCode: 's1', name: '一号站', deviceCount: 3, onlineCount: 2, activeAlarms: 5 }],
    ...patch,
  }
}

function activity(patch: Partial<HomeActivity> = {}): HomeActivity {
  return {
    uplink: { hours: [{ at: NOW - HOUR, count: null }, { at: NOW, count: 120 }], today: 25640, todayDone: 1030, yesterdaySameTime: 1000 },
    alarms: [{ at: NOW - 24 * HOUR, count: 0 }, { at: NOW, count: 6 }],
    ...patch,
  }
}

async function mountView(role: Role = 'TENANT_ADMIN', user: Record<string, unknown> = {}) {
  const router = createTestRouter()
  await router.push('/home')
  await router.isReady()
  const pinia = createTestPinia({ role })
  Object.assign(useAuthStore(pinia).user!, user)
  const wrapper = mount(HomeView, { global: { plugins: [pinia, router, ElementPlus] }, attachTo: document.body })
  await settle()
  return { wrapper, router }
}
type W = Awaited<ReturnType<typeof mountView>>['wrapper']
const block = (w: W, name: string) => w.find(`[data-test="${name}"]`)

describe('HomeView', () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'] })
    vi.setSystemTime(NOW)
    Object.defineProperty(document, 'hidden', { configurable: true, get: () => false })
    vi.clearAllMocks()
    vi.mocked(overviewApi.get).mockResolvedValue(overview())
    vi.mocked(overviewApi.status).mockResolvedValue(status())
    vi.mocked(overviewApi.activity).mockResolvedValue(activity())
  })
  afterEach(() => vi.useRealTimers())

  it('shows the five tiles', async () => {
    const { wrapper } = await mountView()
    expect(block(wrapper, 'tile-online').text()).toMatch(/99 \/ 198[\s\S]*在线率 50%/)
    expect(block(wrapper, 'tile-alarms').text()).toMatch(/6[\s\S]*紧急 1[\s\S]*重要 2[\s\S]*次要 3/)
    expect(block(wrapper, 'tile-mine').text()).toContain('2')
    expect(block(wrapper, 'tile-uplink').text()).toMatch(/25,?640[\s\S]*比昨日同时段 \+3%/)
    expect(block(wrapper, 'tile-dead').text()).toMatch(/4[\s\S]*测点被剔除 3 · 处理出错 1/)
    wrapper.unmount()
  })

  it('leaves hours without statistics empty instead of drawing 0, and explains missing comparisons', async () => {
    const { wrapper } = await mountView()
    const options = wrapper.findAllComponents(WidgetChart).map((c) => c.props('option') as { series: { data: unknown[] }[] })
    expect(options[0].series[0].data).toEqual([null, 120])
    expect(options[1].series[0].data).toEqual([0, 6])
    wrapper.unmount()

    vi.mocked(overviewApi.activity).mockResolvedValue(activity({ uplink: { hours: [], today: 10, todayDone: null, yesterdaySameTime: null } }))
    const second = await mountView()
    expect(block(second.wrapper, 'tile-uplink').text()).toContain('昨日数据完整后显示比较')
    second.wrapper.unmount()
  })

  it('explains why a device needs attention and links every list to its detail page', async () => {
    const { wrapper, router } = await mountView()
    expect(block(wrapper, 'attention').text()).toMatch(/北区气象站[\s\S]*已离线 3 小时[\s\S]*从未上报[\s\S]*今天告警 4 次/)
    expect(block(wrapper, 'sites').text()).toMatch(/一号站[\s\S]*在线 2 \/ 3 · 活跃告警 5/)
    for (const [name, path] of [['attention', '/devices/dk2'], ['open-alarms', '/alarms/7'], ['sites', '/assets?node=SITE:s1']]) {
      await router.push('/home')
      await block(wrapper, name).find('.row').trigger('click')
      await settle()
      expect(router.currentRoute.value.fullPath).toBe(path)
    }
    await router.push('/home')
    await wrapper.find('.by-product .row').trigger('click')
    await settle()
    expect(router.currentRoute.value.params.productKey).toBe('pk1')
    wrapper.unmount()
  })

  it('keeps the other blocks when one request fails, and can retry', async () => {
    vi.mocked(overviewApi.status).mockRejectedValueOnce(new Error('down'))
    const { wrapper } = await mountView()
    expect(block(wrapper, 'attention').find('[data-test="failed"]').exists()).toBe(true)
    expect(block(wrapper, 'tile-online').text()).toContain('99')
    expect(wrapper.find('.by-product').text()).toContain('三相电表（演示）')

    await block(wrapper, 'attention').find('button').trigger('click')
    await settle()
    expect(block(wrapper, 'attention').text()).toContain('北区气象站')
    wrapper.unmount()
  })

  it('hides what the user may not see', async () => {
    vi.mocked(overviewApi.status).mockResolvedValue(status({ alarms: null, sites: null }))
    vi.mocked(overviewApi.activity).mockResolvedValue({ uplink: null, alarms: null })
    const { wrapper } = await mountView('TENANT_VIEWER', { authorizationEnforced: true, permissions: ['device.read'], tenantPermissions: [] })
    for (const name of ['tile-alarms', 'tile-mine', 'tile-uplink', 'tile-dead', 'uplink', 'alarm-trend', 'open-alarms', 'sites']) {
      expect(block(wrapper, name).exists(), name).toBe(false)
    }
    expect(block(wrapper, 'attention').exists()).toBe(true)
    wrapper.unmount()

    vi.mocked(overviewApi.status).mockResolvedValue(status())
    const viewer = await mountView('TENANT_VIEWER')
    expect(block(viewer.wrapper, 'tile-alarms').exists()).toBe(true)
    viewer.wrapper.unmount()
  })

  it('shows — when online status is unavailable and empty texts when all is well', async () => {
    vi.mocked(overviewApi.get).mockResolvedValue(overview({ onlineCount: null, deadLastHour: null }))
    vi.mocked(overviewApi.status).mockResolvedValue(status({ attention: null }))
    const { wrapper } = await mountView()
    expect(block(wrapper, 'tile-online').text()).toMatch(/—[\s\S]*在线状态暂不可用/)
    expect(block(wrapper, 'attention').text()).toContain('在线状态暂不可用')
    wrapper.unmount()

    vi.mocked(overviewApi.status).mockResolvedValue(status({ attention: [], alarms: { critical: 0, major: 0, minor: 0, mine: 0, top: [] } }))
    const good = await mountView()
    expect(good.wrapper.text()).toContain('没有需要关注的设备')
    expect(good.wrapper.text()).toContain('没有待处理的告警')
    good.wrapper.unmount()
  })

  it('refreshes status every 30 seconds, trends every 5 minutes, and stops on unmount', async () => {
    const { wrapper } = await mountView()
    await vi.advanceTimersByTimeAsync(60_000)
    expect(overviewApi.status).toHaveBeenCalledTimes(3)
    expect(overviewApi.activity).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(240_000)
    expect(overviewApi.activity).toHaveBeenCalledTimes(2)
    wrapper.unmount()
    await vi.advanceTimersByTimeAsync(600_000)
    expect(overviewApi.activity).toHaveBeenCalledTimes(2)
  })

  it('offers to create a product only to those who can', async () => {
    vi.mocked(overviewApi.get).mockResolvedValue(overview({ products: [] }))
    const admin = await mountView('TENANT_ADMIN')
    expect(admin.wrapper.find('.by-product').text()).toContain('去创建产品')
    admin.wrapper.unmount()
    const viewer = await mountView('TENANT_VIEWER')
    expect(viewer.wrapper.find('.by-product').text()).not.toContain('去创建产品')
    viewer.wrapper.unmount()
  })

  it('has no Chinese in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(overviewApi.get).mockResolvedValue(overview({ products: [] }))
    vi.mocked(overviewApi.status).mockResolvedValue(status({ attention: [], sites: [], alarms: { critical: 0, major: 0, minor: 0, mine: 0, top: [] } }))
    const { wrapper } = await mountView()
    expect(wrapper.text()).not.toMatch(/[\u4e00-\u9fff]/)
    wrapper.unmount()
  })
})
