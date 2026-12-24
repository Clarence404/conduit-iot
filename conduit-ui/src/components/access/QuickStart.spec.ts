/**
 * QuickStart 组件测试：设备接入五步与系统接入三步的原文；跳到页面的按钮按当前身份能否进入目标页显示（不能进入时只有文字），
 * 跳到接入中心标签的按钮对所有身份显示并发出 navigate。
 */
import { afterEach, describe, expect, it } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import QuickStart from './QuickStart.vue'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'

const mounted: VueWrapper[] = []
async function mountQuick(user: Partial<UserView> = {}) {
  const router = createTestRouter()
  await router.push('/access')
  await router.isReady()
  const wrapper = mount(QuickStart, { global: { plugins: [createTestPinia(user), router, ElementPlus] } })
  mounted.push(wrapper)
  await settle()
  return { wrapper, router }
}
afterEach(() => mounted.splice(0).forEach((w) => w.unmount()))

const PLATFORM: Partial<UserView> = { role: 'PLATFORM_ADMIN', tenantCode: null, tenantName: null }
const IMPERSONATING: Partial<UserView> = { impersonatedBy: 'sysadmin' }
const NO_READ: Partial<UserView> = { role: 'TENANT_VIEWER', authorizationEnforced: true, permissions: [], tenantPermissions: [] }

describe('QuickStart', () => {
  it('shows the device and system steps verbatim', async () => {
    const { wrapper } = await mountQuick()
    const text = wrapper.text()
    expect(text).toContain('建产品：在「产品」中新建产品，定义物模型属性（测点、类型、单位）。')
    expect(text).toContain('建设备：在产品下新建设备或「批量导入」，记下设备 Key 与设备密钥（密钥只显示一次）。')
    expect(text).toContain('连接平台：设备用 MQTT 连接平台，clientId 与 username 为设备 Key，password 为设备密钥；设备详情的「连接参数」列出地址、端口与 topic。')
    expect(text).toContain('上报数据：按物模型向 conduit/{productKey}/{deviceKey}/up/property 发布 JSON。')
    expect(text).toContain('查看数据：设备详情可看在线状态、最新值与历史曲线。')
    expect(text).toContain('创建密钥：在「API 密钥」中为自己（或专用集成账号）创建密钥，完整密钥只显示一次。')
    expect(text).toContain('调用接口：请求头带 Authorization: Bearer cdk_…，调用开放接口。')
    expect(text).toContain('查阅文档：在「接口文档」浏览全部开放接口并在线试调，或下载 OpenAPI 文档导入 Postman / Apifox。')
    expect(wrapper.findAll('[data-test="device-step"]')).toHaveLength(5)
    expect(wrapper.findAll('[data-test="system-step"]')).toHaveLength(3)
  })

  it('gives a tenant admin page buttons that open products, devices and API keys', async () => {
    const { wrapper, router } = await mountQuick()
    for (const [target, path] of [['products', '/products'], ['devices', '/devices'], ['api-keys', '/api-keys']] as const) {
      await wrapper.find(`[data-test="go-${target}"]`).trigger('click')
      await settle()
      expect(router.currentRoute.value.path).toBe(path)
    }
  })

  it('emits navigate for the tab targets, with the 上报格式 anchor for step 4', async () => {
    const { wrapper } = await mountQuick()
    const tabs = wrapper.findAll('[data-test="go-tab"]')
    for (const b of tabs) await b.trigger('click')
    expect(wrapper.emitted('navigate')).toEqual([
      [{ tab: 'device' }],
      [{ tab: 'device', hash: '4-上报格式' }],
      [{ tab: 'api' }],
      [{ tab: 'docs' }],
    ])
  })

  it('shows only text for pages the identity cannot open', async () => {
    const platform = (await mountQuick(PLATFORM)).wrapper
    expect(platform.find('[data-test="go-products"]').exists()).toBe(false)
    expect(platform.find('[data-test="go-devices"]').exists()).toBe(false)
    expect(platform.find('[data-test="go-api-keys"]').exists()).toBe(false)
    expect(platform.findAll('[data-test="go-tab"]')).toHaveLength(4)

    const impersonating = (await mountQuick(IMPERSONATING)).wrapper
    expect(impersonating.find('[data-test="go-products"]').exists()).toBe(true)
    expect(impersonating.find('[data-test="go-api-keys"]').exists()).toBe(false)

    const noRead = (await mountQuick(NO_READ)).wrapper
    expect(noRead.find('[data-test="go-products"]').exists()).toBe(false)
    expect(noRead.find('[data-test="go-devices"]').exists()).toBe(false)
    expect(noRead.find('[data-test="go-api-keys"]').exists()).toBe(true)
  })

  it('renders in English and links to the section of the English guide', async () => {
    setLocale('en', { persist: false })
    const { wrapper } = await mountQuick()
    expect(wrapper.text()).toContain('Create a product: ')
    expect(wrapper.text()).toContain('conduit/{productKey}/{deviceKey}/up/property')
    expect(wrapper.text()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
    await wrapper.findAll('[data-test="go-tab"]')[1].trigger('click')
    expect(wrapper.emitted('navigate')).toEqual([[{ tab: 'device', hash: '4-reporting-format' }]])
  })
})
