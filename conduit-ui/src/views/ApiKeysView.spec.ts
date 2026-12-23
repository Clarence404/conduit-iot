/**
 * ApiKeysView 组件测试（V0.7-A spec 11）：缺省「我的密钥」，?tab=all 切到「全部密钥」并写回 query，没有 apikey.manage 时不显示该标签；
 * 列（cdk_<keyId>_…、访问级别、限流、最后使用相对时间 + IP、已过期红色、状态）、已吊销行无「吊销」、空状态引导创建、吊销确认文案；
 * 「全部密钥」的所属用户列与筛选、无创建；下载 OpenAPI 文档与接入说明的 curl 示例；加载、吊销、下载失败都显示按错误码的中文文案。
 */
import { afterEach, beforeEach, describe, expect, it, vi, type MockInstance } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import ApiKeysView from './ApiKeysView.vue'
import {
  downloadOpenApi,
  listMyApiKeys,
  listTenantApiKeys,
  revokeMyApiKey,
  revokeTenantApiKey,
} from '@/api/apiKeys'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { apiKey, httpError, keyPage } from './apiKeyTestData'
import { setLocale } from '@/i18n'

vi.mock('@/api/apiKeys', () => ({
  listMyApiKeys: vi.fn(),
  createApiKey: vi.fn(),
  revokeMyApiKey: vi.fn(),
  listMyApiKeyCalls: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 20 }),
  listTenantApiKeys: vi.fn(),
  revokeTenantApiKey: vi.fn(),
  listTenantApiKeyCalls: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 20 }),
  downloadOpenApi: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') } }
})

const VIEWER: Partial<UserView> = { role: 'TENANT_VIEWER', authorizationEnforced: true, permissions: ['device.read'], tenantPermissions: ['device.read'] }
const mounted: VueWrapper[] = []

async function mountView(path = '/api-keys', user: Partial<UserView> = {}) {
  const router = createTestRouter()
  await router.push(path)
  await router.isReady()
  const wrapper = mount(ApiKeysView, { global: { plugins: [createTestPinia(user), router, ElementPlus] }, attachTo: document.body })
  mounted.push(wrapper)
  await settle()
  return { wrapper, router }
}

const ROWS = [
  apiKey(),
  apiKey({ id: 2, keyId: 'zzzzzzzzzzz7', name: '旧集成', access: 'FULL', rateLimit: 5, status: 'REVOKED', lastUsedAt: null, lastUsedIp: null }),
  apiKey({ id: 3, keyId: 'yyyyyyyyyyy3', name: '过期集成', expiresAt: '2026-01-01T00:00:00Z', expired: true }),
]

describe('ApiKeysView', () => {
  let toast: MockInstance<typeof ElMessage.error>
  beforeEach(() => {
    vi.clearAllMocks()
    toast = vi.spyOn(ElMessage, 'error')
    vi.mocked(listMyApiKeys).mockResolvedValue(keyPage(ROWS))
    vi.mocked(listTenantApiKeys).mockResolvedValue(keyPage([apiKey({ user: { username: 'alice', displayName: '爱丽丝' } })]))
    vi.mocked(revokeMyApiKey).mockResolvedValue(apiKey({ status: 'REVOKED' }))
    vi.mocked(revokeTenantApiKey).mockResolvedValue(apiKey({ status: 'REVOKED' }))
    vi.mocked(downloadOpenApi).mockResolvedValue(undefined)
  })
  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
  })

  it('opens on 我的密钥 and switches to 全部密钥, writing the tab to the query', async () => {
    const { wrapper, router } = await mountView()
    expect(listMyApiKeys).toHaveBeenCalledWith(1, 10)
    expect(listTenantApiKeys).not.toHaveBeenCalled()
    expect(wrapper.find('.el-tabs__item.is-active').text()).toBe('我的密钥')

    await wrapper.find('#tab-all').trigger('click')
    await settle()
    expect(router.currentRoute.value.query.tab).toBe('all')
    expect(listTenantApiKeys).toHaveBeenCalledWith({ page: 1, size: 10 })
  })

  it('opens 全部密钥 from ?tab=all', async () => {
    const { wrapper } = await mountView('/api-keys?tab=all')
    expect(wrapper.find('.el-tabs__item.is-active').text()).toBe('全部密钥')
    expect(listTenantApiKeys).toHaveBeenCalled()
  })

  it('hides 全部密钥 without apikey.manage and falls back to my keys', async () => {
    const { wrapper } = await mountView('/api-keys?tab=all', VIEWER)
    expect(wrapper.find('#tab-all').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('全部密钥')
    expect(listMyApiKeys).toHaveBeenCalled()
    expect(listTenantApiKeys).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="create"]').exists()).toBe(true)
  })

  it('follows query changes from back / forward navigation', async () => {
    const { wrapper, router } = await mountView()
    await router.push('/api-keys?tab=all')
    await settle()
    expect(wrapper.find('.el-tabs__item.is-active').text()).toBe('全部密钥')
    expect(listTenantApiKeys).toHaveBeenCalledTimes(1)

    router.back()
    await new Promise((resolve) => setTimeout(resolve, 20))
    await settle()
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(wrapper.find('.el-tabs__item.is-active').text()).toBe('我的密钥')

    router.forward()
    await new Promise((resolve) => setTimeout(resolve, 20))
    await settle()
    expect(wrapper.find('.el-tabs__item.is-active').text()).toBe('全部密钥')
    // 已加载过的标签不重复加载
    expect(listTenantApiKeys).toHaveBeenCalledTimes(1)
  })

  it('switching back to 我的密钥 removes tab from the query', async () => {
    const { wrapper, router } = await mountView('/api-keys?tab=all')
    await wrapper.find('#tab-mine').trigger('click')
    await settle()
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(wrapper.find('.el-tabs__item.is-active').text()).toBe('我的密钥')
  })

  it('drops a leftover ?tab=all when 全部密钥 is not allowed', async () => {
    const { router } = await mountView('/api-keys?tab=all&x=1', VIEWER)
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(router.currentRoute.value.query.x).toBe('1')
  })

  it('shows the key columns', async () => {
    const { wrapper } = await mountView()
    const rows = wrapper.findAll('.el-table__body tr')
    expect(rows).toHaveLength(3)
    expect(rows[0].text()).toContain('cdk_abcdefghijk2_…')
    expect(rows[0].text()).toContain('只读')
    expect(rows[0].text()).toContain('20 次/秒')
    expect(rows[0].find('.relative-time').exists()).toBe(true)
    expect(rows[0].text()).toContain('10.0.0.8')
    expect(rows[0].text()).toContain('有效')
    expect(rows[1].text()).toContain('同用户权限')
    expect(rows[1].text()).toContain('5 次/秒')
    expect(rows[1].text()).toContain('已吊销')
    expect(rows[2].find('[data-test="expires"]').classes()).toContain('expired')
    expect(rows[0].find('[data-test="expires"]').classes()).not.toContain('expired')
    expect(rows[0].find('[data-test="revoke"]').exists()).toBe(true)
    expect(rows[1].find('[data-test="revoke"]').exists()).toBe(false)
  })

  it('guides an empty list to create a key', async () => {
    vi.mocked(listMyApiKeys).mockResolvedValue(keyPage([]))
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="empty-create"]').text()).toBe('创建密钥')
  })

  it('confirms revoking with the irreversible warning', async () => {
    const { wrapper } = await mountView()
    await wrapper.find('[data-test="revoke"]').trigger('click')
    await settle()
    expect(vi.mocked(ElMessageBox.confirm).mock.calls[0][0]).toContain('吊销后使用该密钥的集成立即失效，不可恢复')
    expect(revokeMyApiKey).toHaveBeenCalledWith(1)
    expect(listMyApiKeys).toHaveBeenCalledTimes(2)
  })

  it('shows the owner column and filters on 全部密钥, without a create button', async () => {
    const { wrapper } = await mountView('/api-keys?tab=all')
    const panel = wrapper.find('#pane-all')
    expect(panel.find('.el-table__header').text()).toContain('所属用户')
    expect(panel.find('.el-table__body').text()).toContain('爱丽丝')
    expect(panel.find('[data-test="filter-username"]').exists()).toBe(true)
    expect(panel.find('[data-test="filter-status"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="create"]').exists()).toBe(false)
    expect(panel.find('[data-test="empty-create"]').exists()).toBe(false)

    const vm = wrapper.vm as unknown as { allFilters: { keyword: string; username: string; status: string }; searchAll(): Promise<void> }
    vm.allFilters.username = ' alice '
    vm.allFilters.status = 'REVOKED'
    await vm.searchAll()
    expect(listTenantApiKeys).toHaveBeenLastCalledWith({ username: 'alice', status: 'REVOKED', page: 1, size: 10 })

    await panel.find('[data-test="revoke"]').trigger('click')
    await settle()
    expect(revokeTenantApiKey).toHaveBeenCalledWith(1)
  })

  it('downloads the OpenAPI document', async () => {
    const { wrapper } = await mountView()
    await wrapper.find('[data-test="download-openapi"]').trigger('click')
    await settle()
    expect(downloadOpenApi).toHaveBeenCalled()
  })

  it('opens the 接口文档 tab of the access center from 在线文档', async () => {
    const { wrapper, router } = await mountView()
    await wrapper.find('[data-test="open-api-docs"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.path).toBe('/access')
    expect(router.currentRoute.value.query).toEqual({ tab: 'docs' })
  })

  it('opens the 系统接入 tab of the access center from 接入说明', async () => {
    const { wrapper, router } = await mountView()
    expect(wrapper.find('[data-test="open-access-guide"]').text()).toBe('接入说明')
    expect(wrapper.find('[data-test="show-guide"]').text()).toBe('调用示例')
    await wrapper.find('[data-test="open-access-guide"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.path).toBe('/access')
    expect(router.currentRoute.value.query).toEqual({ tab: 'api' })
  })

  it('shows the curl example in the integration guide', async () => {
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="guide"]').exists()).toBe(false)
    await wrapper.find('[data-test="show-guide"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="guide"]').text()).toContain(
      `curl -H "Authorization: Bearer cdk_…" ${window.location.origin}/api/v1/devices`,
    )
  })

  it('shows the mapped message when the list fails to load', async () => {
    vi.mocked(listMyApiKeys).mockRejectedValue(httpError(500, { detail: 'raw english' }))
    const { wrapper } = await mountView()
    expect(toast).toHaveBeenCalledWith('服务暂时不可用，请稍后重试')
    expect(wrapper.text()).toContain('加载失败')
    expect(wrapper.text()).not.toContain('raw english')
  })

  it('shows the mapped message when the tenant list fails to load', async () => {
    vi.mocked(listTenantApiKeys).mockRejectedValue(httpError(403, { detail: 'raw english' }))
    await mountView('/api-keys?tab=all')
    expect(toast).toHaveBeenCalledWith('没有权限执行此操作')
  })

  it('shows the mapped message when revoking fails', async () => {
    vi.mocked(revokeMyApiKey).mockRejectedValue(httpError(409, { code: 'API_KEY_REVOKED', detail: '密钥已吊销' }))
    const { wrapper } = await mountView()
    await wrapper.find('[data-test="revoke"]').trigger('click')
    await settle()
    expect(toast).toHaveBeenCalledWith('密钥已吊销')
  })

  it('shows the mapped message when the download fails', async () => {
    vi.mocked(downloadOpenApi).mockRejectedValue(httpError())
    const { wrapper } = await mountView()
    await wrapper.find('[data-test="download-openapi"]').trigger('click')
    await settle()
    expect(toast).toHaveBeenCalledWith('无法连接服务器，请检查网络')
  })

  it('renders in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(listMyApiKeys).mockResolvedValue(keyPage([apiKey({ name: 'sync', expired: true })]))
    const { wrapper } = await mountView()
    expect(wrapper.find('h2').text()).toBe('API Keys')
    const text = wrapper.text()
    for (const s of ['My keys', 'All keys', 'Read-only', '20 req/s', '(expired)', 'Active', 'Call log', 'Revoke']) expect(text).toContain(s)
    await wrapper.find('[data-test="show-guide"]').trigger('click')
    await settle()
    expect(wrapper.text()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
    await wrapper.find('[data-test="revoke"]').trigger('click')
    await settle()
    expect(ElMessageBox.confirm).toHaveBeenLastCalledWith(
      expect.stringContaining('Revoke the key "sync"?'),
      'Revoke key',
      expect.objectContaining({ confirmButtonText: 'Revoke' }),
    )
  })
})
