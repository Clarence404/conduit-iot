/**
 * DashboardScreenView 组件测试（V0.6-A spec 5.6）：进入大屏强制深色并请求全屏，离开时恢复原主题并退出全屏——
 * 不论是点「退出」、按 Esc，还是浏览器后退 / 路由切换（Review Focus 3）；浏览器拒绝全屏时仍整页显示；时钟每秒更新。
 * 用带 RouterView 的真实路由挂载，路由切换会卸载大屏页，与浏览器后退一致。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { RouterView, createMemoryHistory, createRouter, type Router } from 'vue-router'
import ElementPlus from 'element-plus'
import DashboardScreenView from './DashboardScreenView.vue'
import { dashboardApi, type DashboardView as Board } from '@/api/dashboards'
import { ROUTE_META } from '@/router/meta'
import { createTestPinia } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'

vi.mock('@/utils/echarts', () => ({
  chartLocale: () => 'ZH',
  echarts: { init: vi.fn(() => ({ setOption: vi.fn(), dispose: vi.fn(), resize: vi.fn() })) },
}))
vi.mock('@/api/dashboards', () => ({ dashboardApi: { get: vi.fn() } }))
vi.mock('@/api/telemetry', () => ({ telemetryApi: { latestBatch: vi.fn().mockResolvedValue({ items: [], missing: [] }) } }))
vi.mock('@/api/history', () => ({ historyApi: { query: vi.fn() } }))
vi.mock('@/api/deviceStats', () => ({ deviceStatsApi: { get: vi.fn() } }))
vi.mock('@/api/devices', () => ({ deviceApi: { list: vi.fn() } }))
vi.mock('@/api/alarms', () => ({ listAlarms: vi.fn() }))

const Empty = defineComponent({ render: () => h('div', { 'data-test': 'other-page' }) })

function board(): Board {
  return {
    id: 1, name: '电站大屏', description: null, scope: { type: 'TENANT', code: null, name: null }, widgetCount: 1,
    version: 1, createdByName: 'admin', updatedByName: 'admin', createdAt: '', updatedAt: '', permissions: null,
    layout: { schema: 1, settings: { timeRange: { preset: '24h' }, refresh: '30s' }, widgets: [
      { id: 't1', type: 'TEXT', title: '公告', x: 0, y: 0, w: 6, h: 4, config: { text: '安全生产' } },
    ] },
  }
}

const html = document.documentElement
const mounted: VueWrapper[] = []
let requestFullscreen: ReturnType<typeof vi.fn>
let exitFullscreen: ReturnType<typeof vi.fn>
let fullscreenElement: Element | null = null

async function mountScreen(): Promise<{ wrapper: VueWrapper; router: Router }> {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/dashboards', name: 'dashboards', component: Empty, meta: ROUTE_META.dashboards },
      { path: '/dashboards/:id', name: 'dashboard-view', component: Empty, props: true, meta: ROUTE_META['dashboard-view'] },
      { path: '/dashboards/:id/screen', name: 'dashboard-screen', component: DashboardScreenView, props: true, meta: ROUTE_META['dashboard-screen'] },
    ],
  })
  await router.push('/dashboards/1/screen')
  await router.isReady()
  const wrapper = mount(RouterView, { global: { plugins: [createTestPinia(), router, ElementPlus] }, attachTo: document.body })
  mounted.push(wrapper)
  await flushPromises()
  await flushPromises()
  return { wrapper, router }
}

describe('DashboardScreenView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(dashboardApi.get).mockResolvedValue(board())
    html.classList.remove('dark')
    fullscreenElement = null
    requestFullscreen = vi.fn(async () => {
      fullscreenElement = html
    })
    exitFullscreen = vi.fn(async () => {
      fullscreenElement = null
    })
    Object.defineProperty(html, 'requestFullscreen', { configurable: true, value: requestFullscreen })
    Object.defineProperty(document, 'exitFullscreen', { configurable: true, value: exitFullscreen })
    Object.defineProperty(document, 'fullscreenElement', { configurable: true, get: () => fullscreenElement })
  })

  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
    vi.useRealTimers()
    html.classList.remove('dark')
  })

  it('entersDarkAndRestoresOnExit', async () => {
    const { wrapper, router } = await mountScreen()
    expect(html.classList.contains('dark')).toBe(true)
    expect(requestFullscreen).toHaveBeenCalled()
    expect(wrapper.find('[data-test="screen-name"]').text()).toBe('电站大屏')
    expect(wrapper.find('[data-test="text"]').text()).toBe('安全生产')

    await wrapper.find('[data-test="screen-exit"]').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.name).toBe('dashboard-view')
    expect(router.currentRoute.value.params.id).toBe('1')
    expect(html.classList.contains('dark')).toBe(false)
    expect(exitFullscreen).toHaveBeenCalled()
  })

  it('keeps an already dark theme dark after leaving', async () => {
    html.classList.add('dark')
    const { router } = await mountScreen()
    await router.push('/dashboards')
    await flushPromises()
    expect(html.classList.contains('dark')).toBe(true)
  })

  it('leavingByRouteChangeRestoresThemeAndExitsFullscreen', async () => {
    const { wrapper, router } = await mountScreen()
    expect(html.classList.contains('dark')).toBe(true)
    // 浏览器后退 / 路由切换：页面被卸载
    await router.push('/dashboards')
    await flushPromises()
    expect(wrapper.find('[data-test="other-page"]').exists()).toBe(true)
    expect(html.classList.contains('dark')).toBe(false)
    expect(exitFullscreen).toHaveBeenCalledTimes(1)
  })

  it('fullscreenRejectedStillRendersPage', async () => {
    Object.defineProperty(html, 'requestFullscreen', { configurable: true, value: vi.fn().mockRejectedValue(new TypeError('denied')) })
    const { wrapper, router } = await mountScreen()
    expect(wrapper.find('[data-test="screen-name"]').text()).toBe('电站大屏')
    expect(wrapper.find('[data-test="text"]').text()).toBe('安全生产')
    expect(html.classList.contains('dark')).toBe(true)
    await router.push('/dashboards')
    await flushPromises()
    // 没进入全屏，离开时不调用 exitFullscreen（未全屏时调用会被拒绝）
    expect(exitFullscreen).not.toHaveBeenCalled()
    expect(html.classList.contains('dark')).toBe(false)
  })

  it('exits fullscreen that is granted only after the page has already been left', async () => {
    let grant: () => void = () => undefined
    Object.defineProperty(html, 'requestFullscreen', {
      configurable: true,
      value: vi.fn(() => new Promise<void>((resolve) => {
        grant = () => {
          fullscreenElement = html
          resolve()
        }
      })),
    })
    const { router } = await mountScreen()
    await router.push('/dashboards')
    await flushPromises()
    expect(exitFullscreen).not.toHaveBeenCalled()
    grant()
    await flushPromises()
    expect(exitFullscreen).toHaveBeenCalledTimes(1)
    expect(router.currentRoute.value.name).toBe('dashboards')
  })

  it('clockTicksEverySecond', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] })
    vi.setSystemTime(new Date(2026, 11, 16, 9, 5, 7))
    const { wrapper } = await mountScreen()
    expect(wrapper.find('[data-test="screen-clock"]').text()).toBe('2026-12-16 09:05:07')
    vi.advanceTimersByTime(1000)
    await wrapper.vm.$nextTick()
    expect(wrapper.find('[data-test="screen-clock"]').text()).toBe('2026-12-16 09:05:08')
  })

  it('escReturnsToViewPage', async () => {
    const { router } = await mountScreen()
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushPromises()
    expect(router.currentRoute.value.name).toBe('dashboard-view')
    expect(html.classList.contains('dark')).toBe(false)
  })

  it('returns to the view page when the browser leaves fullscreen (Esc in fullscreen)', async () => {
    const { router } = await mountScreen()
    fullscreenElement = null
    document.dispatchEvent(new Event('fullscreenchange'))
    await flushPromises()
    expect(router.currentRoute.value.name).toBe('dashboard-view')
  })

  it('renders in English with an Intl clock', async () => {
    setLocale('en', { persist: false })
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] })
    vi.setSystemTime(new Date(2026, 11, 16, 9, 5, 7))
    const b = board()
    b.name = 'Plant'
    b.layout!.widgets = [{ id: 't1', type: 'TEXT', title: 'Notice', x: 0, y: 0, w: 6, h: 4, config: { text: 'Safety first' } }]
    vi.mocked(dashboardApi.get).mockResolvedValue(b)
    const { wrapper } = await mountScreen()
    const clock = wrapper.find('[data-test="screen-clock"]').text()
    expect(clock).toContain('Dec 16, 2026')
    expect(clock).toMatch(/9:05:07\s?AM/)
    expect(wrapper.find('[data-test="screen-exit"]').text()).toBe('Exit (Esc)')
    expect(wrapper.text()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
  })
})
