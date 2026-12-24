/**
 * AccessCenterView 组件测试：四个标签（快速开始缺省 / 设备接入 / 系统接入 / 接口文档）与 query tab 双向同步（含前进后退、非法值回落），
 * 快速开始与文档内链接跳到对应标签并滚动到锚点（只滚动标签内容区，不滚动页面），各标签内容在自己的滚动区内，系统接入页首的「API 密钥」入口按身份显示，接口文档标签挂载 ApiDocsPanel。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import AccessCenterView from './AccessCenterView.vue'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'
import { stubScrollGeometry } from '@/test/scrollGeometry'

const mounted: VueWrapper[] = []
async function mountView(path = '/access', user: Partial<UserView> = {}) {
  const router = createTestRouter()
  await router.push(path)
  await router.isReady()
  const wrapper = mount(AccessCenterView, {
    global: {
      plugins: [createTestPinia(user), router, ElementPlus],
      stubs: { ApiDocsPanel: { template: '<div data-test="api-docs-panel" />' } },
    },
    attachTo: document.body,
  })
  mounted.push(wrapper)
  await settle()
  return { wrapper, router }
}

/** 当前激活的标签名 */
function activeTab(wrapper: VueWrapper): string {
  return wrapper.find('.el-tabs__item.is-active').attributes('id') ?? ''
}

describe('AccessCenterView', () => {
  let geo: ReturnType<typeof stubScrollGeometry>
  beforeEach(() => {
    Element.prototype.scrollIntoView = vi.fn()
    geo = stubScrollGeometry()
  })
  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
    geo.restore()
  })

  /** 指定标签面板内的滚动区 */
  function area(wrapper: VueWrapper, tab: string): Element {
    return wrapper.find(`#pane-${tab} [data-test="scroll-area"]`).element
  }

  it('opens on 快速开始 with the page header', async () => {
    const { wrapper } = await mountView()
    expect(wrapper.find('h2').text()).toBe('接入中心')
    expect(activeTab(wrapper)).toBe('tab-quick')
    expect(wrapper.findAll('[data-test="device-step"]')).toHaveLength(5)
    expect(wrapper.findAll('.el-tabs__item').map((t) => t.text())).toEqual(['快速开始', '设备接入', '系统接入', '接口文档'])
  })

  it('opens the tab named in the query and falls back to 快速开始 for unknown values', async () => {
    const device = (await mountView('/access?tab=device')).wrapper
    expect(activeTab(device)).toBe('tab-device')
    expect(device.find('[id="4-上报格式"]').exists()).toBe(true)
    const api = (await mountView('/access?tab=api')).wrapper
    expect(api.find('[data-test="doc-body"] h1').text()).toContain('API')
    const docs = (await mountView('/access?tab=docs')).wrapper
    expect(docs.find('[data-test="api-docs-panel"]').exists()).toBe(true)
    const bad = (await mountView('/access?tab=nope')).wrapper
    expect(activeTab(bad)).toBe('tab-quick')
  })

  it('writes the clicked tab to the query with replace, dropping it for 快速开始', async () => {
    const { wrapper, router } = await mountView('/access?x=1')
    await wrapper.find('#tab-api').trigger('click')
    await settle()
    expect(router.currentRoute.value.query).toEqual({ x: '1', tab: 'api' })
    await wrapper.find('#tab-quick').trigger('click')
    await settle()
    expect(router.currentRoute.value.query).toEqual({ x: '1' })
  })

  it('follows back and forward', async () => {
    const { wrapper, router } = await mountView()
    await router.push('/access?tab=device')
    await settle()
    expect(activeTab(wrapper)).toBe('tab-device')
    router.back()
    await settle()
    await new Promise((r) => setTimeout(r, 0))
    await settle()
    expect(activeTab(wrapper)).toBe('tab-quick')
    router.forward()
    await settle()
    await new Promise((r) => setTimeout(r, 0))
    await settle()
    expect(activeTab(wrapper)).toBe('tab-device')
  })

  it('puts every tab inside its own scroll area', async () => {
    for (const tab of ['quick', 'device', 'api', 'docs']) {
      const { wrapper } = await mountView(`/access?tab=${tab}`)
      expect(wrapper.find(`#pane-${tab} [data-test="scroll-area"]`).exists()).toBe(true)
      expect(wrapper.find('.el-tabs__header [data-test="scroll-area"]').exists()).toBe(false)
    }
  })

  it('jumps from 快速开始 step 4 to the 上报格式 section of 设备接入, scrolling only that tab\'s scroll area', async () => {
    const { wrapper, router } = await mountView()
    await wrapper.findAll('[data-test="go-tab"]')[1].trigger('click')
    await settle()
    expect(router.currentRoute.value.query.tab).toBe('device')
    expect(activeTab(wrapper)).toBe('tab-device')
    const call = geo.calls.at(-1)
    expect(call?.container).toBe(area(wrapper, 'device'))
    expect(geo.headingId(call)).toBe('4-上报格式')
    expect(Element.prototype.scrollIntoView).not.toHaveBeenCalled()
  })

  it('shows 回到顶部 on 快速开始 after scrolling and returns that area to the top', async () => {
    const { wrapper } = await mountView()
    const quick = area(wrapper, 'quick')
    const button = () => wrapper.find('#pane-quick [data-test="back-to-top"]')
    expect(button().isVisible()).toBe(false)
    geo.scroll(quick, 200)
    await settle()
    expect(button().isVisible()).toBe(true)
    await button().trigger('click')
    await settle()
    expect(geo.calls.at(-1)).toEqual({ container: quick, top: 0 })
    expect(button().isVisible()).toBe(false)
  })

  it('scrolls to §4 only once 设备接入 is the active tab, also when that tab was rendered before, and again on repeat', async () => {
    const { wrapper, router } = await mountView()
    // 先渲染一次设备接入标签，再回到快速开始：设备接入面板此时已存在但被隐藏
    await wrapper.find('#tab-device').trigger('click')
    await settle()
    await wrapper.find('#tab-quick').trigger('click')
    await settle()
    const seen: { id: string | undefined; tab: unknown; visible: boolean }[] = []
    const record = Element.prototype.scrollTo
    Element.prototype.scrollTo = function (this: HTMLElement, options?: ScrollToOptions | number) {
      (record as (o?: ScrollToOptions) => void).call(this, options as ScrollToOptions)
      const pane = this.closest('.el-tab-pane') as HTMLElement | null
      seen.push({ id: geo.headingId(geo.calls.at(-1)), tab: router.currentRoute.value.query.tab, visible: pane?.style.display !== 'none' })
    } as typeof Element.prototype.scrollTo
    await wrapper.findAll('[data-test="go-tab"]')[1].trigger('click')
    await settle()
    expect(seen).toEqual([{ id: '4-上报格式', tab: 'device', visible: true }])
    await wrapper.find('#tab-quick').trigger('click')
    await settle()
    await wrapper.findAll('[data-test="go-tab"]')[1].trigger('click')
    await settle()
    expect(seen).toHaveLength(2)
    expect(seen[1]).toEqual({ id: '4-上报格式', tab: 'device', visible: true })
  })

  it('shows the API 密钥 entry on 系统接入 only to identities that may open it', async () => {
    const { wrapper, router } = await mountView('/access?tab=api')
    await wrapper.find('[data-test="open-api-keys"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.path).toBe('/api-keys')
    const platform = (await mountView('/access?tab=api', { role: 'PLATFORM_ADMIN', tenantCode: null, tenantName: null })).wrapper
    expect(platform.find('[data-test="open-api-keys"]').exists()).toBe(false)
    const impersonating = (await mountView('/access?tab=api', { impersonatedBy: 'sysadmin' })).wrapper
    expect(impersonating.find('[data-test="open-api-keys"]').exists()).toBe(false)
  })

  it('renders in English and says the guides are Chinese only', async () => {
    setLocale('en', { persist: false })
    const NOTICE = 'This guide is currently available in Chinese only.'
    const { wrapper } = await mountView()
    expect(wrapper.find('h2').text()).toBe('Access Center')
    expect(wrapper.findAll('.el-tabs__item').map((t) => t.text())).toEqual(['Quick start', 'Device access', 'System access', 'API docs'])
    expect(wrapper.text()).not.toContain(NOTICE)
    for (const tab of ['device', 'api']) {
      const w = (await mountView(`/access?tab=${tab}`)).wrapper
      expect(w.find('[data-test="chinese-only"]').text()).toBe(NOTICE)
    }
  })

  it('shows no Chinese-only notice in Chinese', async () => {
    const { wrapper } = await mountView('/access?tab=device')
    expect(wrapper.find('[data-test="chinese-only"]').exists()).toBe(false)
  })
})
