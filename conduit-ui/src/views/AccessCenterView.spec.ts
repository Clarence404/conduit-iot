/**
 * AccessCenterView 组件测试：四个标签（快速开始缺省 / 设备接入 / 系统接入 / 接口文档）与 query tab 双向同步（含前进后退、非法值回落），
 * 快速开始与文档内链接跳到对应标签并滚动到锚点，系统接入页首的「API 密钥」入口按身份显示，接口文档标签挂载 ApiDocsPanel。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import AccessCenterView from './AccessCenterView.vue'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'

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
  beforeEach(() => {
    Element.prototype.scrollIntoView = vi.fn()
  })
  afterEach(() => mounted.splice(0).forEach((w) => w.unmount()))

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

  it('jumps from 快速开始 step 4 to the 上报格式 section of 设备接入', async () => {
    const scroll = vi.fn()
    Element.prototype.scrollIntoView = scroll
    const { wrapper, router } = await mountView()
    await wrapper.findAll('[data-test="go-tab"]')[1].trigger('click')
    await settle()
    expect(router.currentRoute.value.query.tab).toBe('device')
    expect(activeTab(wrapper)).toBe('tab-device')
    expect((scroll.mock.contexts.at(-1) as HTMLElement).id).toBe('4-上报格式')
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
})
