/**
 * PlatformApiKeysView 组件测试：列（cdp_ 前缀、访问级别「完整」、创建人）、快到期与已过期的显示、已吊销行没有「吊销」、
 * 筛选、吊销确认与失败提示、调用记录走平台接口、英文文案。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import PlatformApiKeysView from './PlatformApiKeysView.vue'
import { listPlatformApiKeyCalls, listPlatformApiKeys, revokePlatformApiKey } from '@/api/platformApiKeys'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { apiKey, httpError, keyPage } from './apiKeyTestData'
import { setLocale } from '@/i18n'

vi.mock('@/api/platformApiKeys', () => ({
  listPlatformApiKeys: vi.fn(),
  createPlatformApiKey: vi.fn(),
  revokePlatformApiKey: vi.fn(),
  listPlatformApiKeyCalls: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 20 }),
}))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') } }
})

const inDays = (n: number) => new Date(Date.now() + n * 86_400_000 - 60_000).toISOString()
const ROWS = [
  apiKey({ name: '巡检脚本', expiresAt: inDays(30), createdByName: 'sysadmin' }),
  apiKey({ id: 2, name: '开户系统', access: 'FULL', expiresAt: inDays(5) }),
  apiKey({ id: 3, name: '旧脚本', status: 'REVOKED', expiresAt: inDays(5) }),
  apiKey({ id: 4, name: '过期脚本', expired: true, expiresAt: inDays(-1) }),
]
const mounted: VueWrapper[] = []

async function mountView() {
  const router = createTestRouter()
  await router.push('/platform-api-keys')
  await router.isReady()
  const user = { role: 'PLATFORM_ADMIN' as const, tenantCode: null, tenantName: null }
  const wrapper = mount(PlatformApiKeysView, { global: { plugins: [createTestPinia(user), router, ElementPlus] }, attachTo: document.body })
  mounted.push(wrapper)
  await settle()
  return { wrapper, router }
}

describe('PlatformApiKeysView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(listPlatformApiKeys).mockResolvedValue(keyPage(ROWS, 50))
    vi.mocked(revokePlatformApiKey).mockResolvedValue(ROWS[0])
  })
  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
    setLocale('zh-CN')
  })

  it('shows the platform prefix, expiry warnings and no revoke on revoked keys', async () => {
    const { wrapper } = await mountView()
    const rows = wrapper.findAll('.el-table__row')
    expect(rows[0].find('[data-test="masked"]').text()).toBe('cdp_abcdefghijk2_…')
    expect(rows[0].text()).toContain('sysadmin')
    expect(rows[0].find('[data-test="expiring"]').exists()).toBe(false)
    expect(rows[1].text()).toContain('完整')
    expect(rows[1].find('[data-test="expiring"]').text()).toBe('5 天内到期')
    expect(rows[2].find('[data-test="expiring"]').exists()).toBe(false)
    expect(rows[2].find('[data-test="revoke"]').exists()).toBe(false)
    expect(rows[3].find('[data-test="expires"]').classes()).toContain('expired')
    expect(rows[3].text()).toContain('（已过期）')
  })

  it('still warns on a fresh 7-day key when the browser clock is behind the server', async () => {
    vi.mocked(listPlatformApiKeys).mockResolvedValue(keyPage([apiKey({ expiresAt: new Date(Date.now() + 7 * 86_400_000 + 120_000).toISOString() })], 50))
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="expiring"]').text()).toBe('7 天内到期')
  })

  it('applies filters on search and drops them on reset', async () => {
    const { wrapper } = await mountView()
    const vm = wrapper.vm as unknown as { filters: { keyword: string; status: string }; search(): Promise<void> }
    vm.filters.keyword = ' 巡检 '
    vm.filters.status = 'ACTIVE'
    await vm.search()
    expect(listPlatformApiKeys).toHaveBeenLastCalledWith({ keyword: '巡检', status: 'ACTIVE', page: 1, size: 10 })
    vm.filters.keyword = ''
    vm.filters.status = ''
    await vm.search()
    expect(listPlatformApiKeys).toHaveBeenLastCalledWith({ page: 1, size: 10 })
  })

  it('revokes after confirmation, reports failures and always reloads', async () => {
    const toast = vi.spyOn(ElMessage, 'error')
    const { wrapper } = await mountView()
    await wrapper.findAll('[data-test="revoke"]')[0].trigger('click')
    await settle()
    expect(vi.mocked(ElMessageBox.confirm).mock.calls[0][0]).toContain('巡检脚本')
    expect(revokePlatformApiKey).toHaveBeenCalledWith(1)
    expect(listPlatformApiKeys).toHaveBeenCalledTimes(2)
    vi.mocked(revokePlatformApiKey).mockRejectedValue(httpError(409, { code: 'API_KEY_REVOKED', detail: '密钥已吊销' }))
    await wrapper.findAll('[data-test="revoke"]')[0].trigger('click')
    await settle()
    expect(toast).toHaveBeenCalledWith('密钥已吊销')
    expect(listPlatformApiKeys).toHaveBeenCalledTimes(3)
    vi.mocked(ElMessageBox.confirm).mockRejectedValueOnce('cancel')
    await wrapper.findAll('[data-test="revoke"]')[0].trigger('click')
    await settle()
    expect(revokePlatformApiKey).toHaveBeenCalledTimes(2)
  })

  it('opens the call log from the platform endpoint and links to the docs', async () => {
    const { wrapper, router } = await mountView()
    await wrapper.findAll('[data-test="calls"]')[1].trigger('click')
    await settle()
    expect(listPlatformApiKeyCalls).toHaveBeenCalledWith(2, { page: 1, size: 20 })
    await wrapper.find('[data-test="open-api-docs"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.fullPath).toBe('/access?tab=docs')
  })

  it('renders in English', async () => {
    setLocale('en')
    vi.mocked(listPlatformApiKeys).mockResolvedValue(keyPage([apiKey({ expiresAt: inDays(1) })], 50))
    const { wrapper } = await mountView()
    expect(wrapper.text()).toContain('Platform Keys')
    expect(wrapper.find('[data-test="expiring"]').text()).toBe('Expires within 1 day')
  })
})
