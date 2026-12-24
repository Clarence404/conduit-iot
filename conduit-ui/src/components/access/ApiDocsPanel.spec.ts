/**
 * ApiDocsPanel 组件测试（接入中心「接口文档」标签）：以拉到的 OpenAPI 文档调用 SwaggerUI（选项固定、不让它自己按 URL 拉取、不持久化令牌），
 * 拦截器补当前登录令牌；文档加载失败显示按错误码映射的中文文案并可重试，组件加载失败显示固定文案；渲染卡片为浅色；页头说明与下载按钮；卸载时清空渲染节点。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import ApiDocsPanel from './ApiDocsPanel.vue'
import { downloadOpenApi, fetchOpenApi } from '@/api/apiKeys'
import { loadSwaggerUI } from '@/utils/swaggerLoader'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { httpError } from '@/views/apiKeyTestData'
import { setLocale } from '@/i18n'

vi.mock('@/api/apiKeys', () => ({
  fetchOpenApi: vi.fn(),
  downloadOpenApi: vi.fn(),
}))
vi.mock('@/utils/swaggerLoader', () => ({ loadSwaggerUI: vi.fn() }))

const SPEC = { openapi: '3.1.0', info: { title: 'Conduit IoT', version: '1' }, paths: {} }
const INTRO =
  '以下为对 API 密钥开放的接口，与「下载 OpenAPI 文档」内容相同。在线试调以当前登录身份执行（也可在 Authorize 中填写 cdk_… 密钥）；平台管理员请代入租户或使用租户用户的密钥；登录过期请刷新页面。'

/** SwaggerUI 构造函数的替身：把内容写进 domNode，便于断言卸载时清空 */
const swaggerUI = vi.fn((opts: { domNode: HTMLElement }) => {
  opts.domNode.innerHTML = '<div class="swagger-ui">rendered</div>'
  return {}
})

const mounted: VueWrapper[] = []

async function mountView(user: Partial<UserView> = {}) {
  const router = createTestRouter()
  await router.push('/access?tab=docs')
  await router.isReady()
  const wrapper = mount(ApiDocsPanel, { global: { plugins: [createTestPinia(user), router, ElementPlus] }, attachTo: document.body })
  mounted.push(wrapper)
  await settle()
  return wrapper
}

/** 最近一次调用 SwaggerUI 的选项 */
function lastOptions(): Record<string, unknown> {
  return swaggerUI.mock.calls.at(-1)![0] as unknown as Record<string, unknown>
}

describe('ApiDocsPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    localStorage.clear()
    vi.mocked(fetchOpenApi).mockResolvedValue(SPEC)
    vi.mocked(loadSwaggerUI).mockResolvedValue(swaggerUI as never)
    vi.mocked(downloadOpenApi).mockResolvedValue(undefined)
  })
  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
  })

  it('rendersWithSpec', async () => {
    const wrapper = await mountView()
    expect(swaggerUI).toHaveBeenCalledTimes(1)
    const opts = lastOptions()
    expect(opts.spec).toEqual(SPEC)
    expect(opts.url).toBeUndefined()
    expect(opts.domNode).toBe(wrapper.find('[data-test="swagger"]').element)
    expect(opts).toMatchObject({
      deepLinking: false,
      docExpansion: 'none',
      defaultModelsExpandDepth: 0,
      tryItOutEnabled: false,
      persistAuthorization: false,
      showMutatedRequest: false,
    })
    expect(wrapper.find('[data-test="swagger"]').text()).toContain('rendered')
  })

  it('lets the platform admin switch between platform and tenant APIs, defaulting to platform', async () => {
    const wrapper = await mountView({ role: 'PLATFORM_ADMIN', tenantCode: null, tenantName: null })
    expect(fetchOpenApi).toHaveBeenLastCalledWith('platform')
    expect(wrapper.find('[data-test="intro"]').text()).toContain('cdp_')
    await wrapper.find('[data-test="download-openapi"]').trigger('click')
    expect(downloadOpenApi).toHaveBeenLastCalledWith('platform')
    await wrapper.find('[data-test="docs-scope"] input[value="tenant"]').setValue(true)
    await settle()
    expect(fetchOpenApi).toHaveBeenLastCalledWith('tenant')
    expect(wrapper.find('[data-test="intro"]').text()).toBe(INTRO)
    expect(swaggerUI).toHaveBeenCalledTimes(2)
  })

  it('shows no switch to tenant users', async () => {
    const wrapper = await mountView()
    expect(wrapper.find('[data-test="docs-scope"]').exists()).toBe(false)
    expect(fetchOpenApi).toHaveBeenLastCalledWith('tenant')
  })

  it('adds the login token to try-it-out requests that carry no Authorization', async () => {
    await mountView()
    const intercept = lastOptions().requestInterceptor as (r: { headers: Record<string, string> }) => { headers: Record<string, string> }
    expect(intercept({ headers: {} }).headers.Authorization).toBe('Bearer token')
    expect(intercept({ headers: { Authorization: 'Bearer cdk_x' } }).headers.Authorization).toBe('Bearer cdk_x')
  })

  it('adds Accept-Language of the current UI language to try-it-out requests', async () => {
    await mountView()
    const intercept = lastOptions().requestInterceptor as (r: { headers: Record<string, string> }) => { headers: Record<string, string> }
    expect(intercept({ headers: {} }).headers).toMatchObject({ Authorization: 'Bearer token', 'Accept-Language': 'zh-CN' })
    setLocale('en', { persist: false })
    expect(intercept({ headers: {} }).headers['Accept-Language']).toBe('en')
    expect(lastOptions().showMutatedRequest).toBe(false)
  })

  it('doesNotPersistToken', async () => {
    const before = Object.keys(localStorage)
    await mountView()
    expect(lastOptions().persistAuthorization).toBe(false)
    expect(Object.keys(localStorage)).toEqual(before)
  })

  it('loadErrorShowsMappedMessage', async () => {
    vi.mocked(fetchOpenApi).mockRejectedValueOnce(httpError(500, { detail: 'Internal Server Error' }))
    const wrapper = await mountView()
    const error = wrapper.find('[data-test="load-error"]')
    expect(error.text()).toContain('服务暂时不可用，请稍后重试')
    expect(error.text()).not.toContain('Internal Server Error')
    expect(swaggerUI).not.toHaveBeenCalled()
    await wrapper.find('[data-test="retry"]').trigger('click')
    await settle()
    expect(fetchOpenApi).toHaveBeenCalledTimes(2)
    expect(swaggerUI).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-test="load-error"]').exists()).toBe(false)
  })

  it('importErrorShowsComponentMessage', async () => {
    vi.mocked(loadSwaggerUI).mockRejectedValueOnce(new TypeError('Failed to fetch dynamically imported module'))
    const wrapper = await mountView()
    const error = wrapper.find('[data-test="load-error"]')
    expect(error.text()).toContain('接口文档组件加载失败，请刷新页面重试')
    expect(error.text()).not.toContain('Failed to fetch')
    expect(wrapper.find('[data-test="retry"]').exists()).toBe(true)
  })

  it('shows a skeleton while loading', async () => {
    vi.mocked(fetchOpenApi).mockReturnValue(new Promise(() => {}))
    const wrapper = await mountView()
    expect(wrapper.find('.el-skeleton').exists()).toBe(true)
    expect(swaggerUI).not.toHaveBeenCalled()
  })

  it('lightCardClass', async () => {
    const wrapper = await mountView()
    expect(wrapper.find('.api-docs-card [data-test="swagger"]').exists()).toBe(true)
  })

  it('intro text', async () => {
    const wrapper = await mountView()
    expect(wrapper.find('[data-test="intro"]').text()).toBe(INTRO)
  })

  it('downloadButton', async () => {
    const wrapper = await mountView()
    await wrapper.find('[data-test="download-openapi"]').trigger('click')
    await settle()
    expect(downloadOpenApi).toHaveBeenCalled()
  })

  it('shows the mapped message when the download fails', async () => {
    const toast = vi.spyOn(ElMessage, 'error')
    vi.mocked(downloadOpenApi).mockRejectedValueOnce(httpError(429, { code: 'RATE_LIMITED', detail: '请求过于频繁' }))
    const wrapper = await mountView()
    await wrapper.find('[data-test="download-openapi"]').trigger('click')
    await settle()
    expect(toast).toHaveBeenCalledWith('请求过于频繁')
  })

  it('clears the rendered node on unmount', async () => {
    const wrapper = await mountView()
    const node = wrapper.find('[data-test="swagger"]').element as HTMLElement
    expect(node.innerHTML).not.toBe('')
    mounted.splice(0).forEach((w) => w.unmount())
    expect(node.innerHTML).toBe('')
  })

  it('renders in English and reloads the document when the language changes', async () => {
    setLocale('en', { persist: false })
    const wrapper = await mountView()
    expect(wrapper.find('[data-test="intro"]').text()).toContain('APIs open to API keys')
    expect(wrapper.text()).toContain('Download OpenAPI document')
    expect(wrapper.text()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
    const calls = vi.mocked(fetchOpenApi).mock.calls.length
    setLocale('zh-CN', { persist: false })
    await settle()
    expect(vi.mocked(fetchOpenApi).mock.calls.length).toBe(calls + 1)
  })
})
