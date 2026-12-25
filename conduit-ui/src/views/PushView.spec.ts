/** 数据推送页（V0.7-B）：列表与状态文案、新建后只显示一次的密钥、编辑时凭据的三种处理、测试、停用确认、推送记录与重发、英文、菜单与路由权限。 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import PushView from './PushView.vue'
import DeliveriesDrawer from '@/components/push/DeliveriesDrawer.vue'
import WebhookDialog from '@/components/push/WebhookDialog.vue'
import { dataForwardApi } from '@/api/dataForwards'
import { webhookApi, type Delivery, type Webhook } from '@/api/webhooks'
import { setLocale } from '@/i18n'
import { menuGroupsFor } from '@/layouts/menu'
import { accessRedirect } from '@/router/access'
import { ROUTE_META } from '@/router/meta'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'

vi.mock('@/api/webhooks', () => ({
  webhookApi: {
    list: vi.fn(),
    create: vi.fn(),
    update: vi.fn(),
    remove: vi.fn(),
    enable: vi.fn(),
    disable: vi.fn(),
    rotateSecret: vi.fn(),
    test: vi.fn(),
    deliveries: vi.fn(),
    delivery: vi.fn(),
    resend: vi.fn(),
    resendFailed: vi.fn(),
  },
}))
vi.mock('@/api/dataForwards', () => ({ dataForwardApi: { list: vi.fn() } }))
vi.mock('@/components/org/OrgTreeSelect.vue', () => ({ default: { template: '<div data-test="scope" />' } }))

enableAutoUnmount(afterEach)

function hook(patch: Partial<Webhook> = {}): Webhook {
  return {
    id: 1,
    name: 'MES',
    url: 'https://mes.example.com/hook?token=t0ken',
    onAlarm: true,
    onHandling: false,
    onPresence: false,
    severities: [],
    scope: { type: 'TENANT', code: null, name: null },
    enabled: true,
    hasAuthorization: false,
    health: 'NORMAL',
    lastError: null,
    lastHttpStatus: 200,
    lastResultAt: '2026-12-24T09:00:00Z',
    nextProbeAt: null,
    pending: 0,
    failed: 0,
    version: 3,
    createdByName: 'a',
    updatedByName: 'a',
    createdAt: '2026-12-24T08:00:00Z',
    updatedAt: '2026-12-24T08:00:00Z',
    ...patch,
  }
}

function delivery(patch: Partial<Delivery> = {}): Delivery {
  return {
    id: 9,
    uid: 'u-9',
    event: 'alarm.opened',
    subject: 'dev-01',
    occurredAt: '2026-12-24T09:00:00Z',
    status: 'FAILED',
    attempts: 10,
    nextAttemptAt: null,
    error: 'HTTP_STATUS',
    httpStatus: 503,
    durationMs: 12,
    createdAt: '2026-12-24T09:00:00Z',
    finishedAt: '2026-12-24T10:00:00Z',
    ...patch,
  }
}

async function mountView() {
  const router = createTestRouter()
  await router.push('/push')
  const wrapper = mount(PushView, { global: { plugins: [createTestPinia(), router, ElementPlus] }, attachTo: document.body })
  await settle()
  return wrapper
}

const body = () => document.body.textContent ?? ''
const click = async (test: string) => {
  ;(document.body.querySelector(`[data-test="${test}"]`) as HTMLElement).click()
  await settle()
}
const fill = async (test: string, value: string) => {
  const el = document.body.querySelector(`[data-test="${test}"]`) as HTMLInputElement
  const input = el.tagName === 'INPUT' ? el : (el.querySelector('input') as HTMLInputElement)
  input.value = value
  input.dispatchEvent(new Event('input'))
  await settle()
}

describe('PushView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    document.body.innerHTML = ''
    vi.mocked(webhookApi.list).mockResolvedValue([hook()])
  })
  afterEach(() => {
    vi.restoreAllMocks()
    setLocale('zh-CN', { persist: false })
  })

  it('shows host only, content, scope and why an address is abnormal', async () => {
    vi.mocked(webhookApi.list).mockResolvedValue([
      hook({ onPresence: true, severities: ['CRITICAL'] }),
      hook({ id: 2, name: '大屏', health: 'ABNORMAL', lastError: 'HTTP_STATUS', lastHttpStatus: 503, pending: 36, nextProbeAt: '2026-12-24T09:05:00Z', scope: { type: 'PROJECT', code: 'p', name: '东区' } }),
    ])
    const text = (await mountView()).text()
    expect(text).toContain('mes.example.com')
    expect(text).not.toContain('t0ken')
    expect(text).toContain('告警开启与恢复、设备上下线')
    expect(text).toContain('紧急')
    for (const s of ['异常', '等待 36 条', '对方返回 503', '再试', '东区', '全租户']) expect(text).toContain(s)
  })

  it('validates, creates and shows the secret once', async () => {
    vi.mocked(webhookApi.create).mockResolvedValue({ webhook: hook(), secret: 'whsec_abc' })
    await mountView()
    await click('push-create')
    await click('push-save')
    expect(body()).toContain('名称须为 1～64 个字符')
    await fill('push-name', '工单系统')
    await fill('push-url', 'mes.example.com')
    await click('push-save')
    expect(body()).toContain('请填写完整的 http 或 https 地址')
    await fill('push-url', 'https://mes.example.com/hook')
    await click('push-save')
    expect(webhookApi.create).toHaveBeenCalledWith({
      name: '工单系统',
      url: 'https://mes.example.com/hook',
      onAlarm: true,
      onHandling: false,
      onPresence: false,
      severities: [],
      scope: { type: 'TENANT' },
    })
    expect(document.body.querySelector('[data-test="push-secret"]')?.textContent).toBe('whsec_abc')
    await click('secret-close')
    expect(document.body.querySelector('[data-test="push-secret"]')?.textContent ?? '').not.toContain('whsec_abc')
  })

  it('keeps, replaces or clears the stored Authorization', async () => {
    vi.mocked(webhookApi.update).mockResolvedValue(hook())
    const wrapper = mount(WebhookDialog, {
      props: { modelValue: true, webhook: hook({ hasAuthorization: true, scope: { type: 'SITE', code: 's1', name: 'S' } }) },
      global: { plugins: [ElementPlus] },
      attachTo: document.body,
    })
    await settle()
    const form = (wrapper.vm as unknown as { form: { authMode: string; authorization: string } }).form
    await click('push-save')
    const sent = () => vi.mocked(webhookApi.update).mock.lastCall![1]
    expect(sent()).toMatchObject({ scope: { siteCode: 's1' }, expectedVersion: 3 })
    expect(sent()).not.toHaveProperty('authorization')
    form.authMode = 'replace'
    await click('push-save')
    expect(body()).toContain('请填写新的 Authorization')
    form.authorization = ' Bearer x '
    await click('push-save')
    expect(sent().authorization).toBe('Bearer x')
    form.authMode = 'clear'
    await click('push-save')
    expect(sent().authorization).toBe('')
  })

  it('reports the test result and confirms before disabling', async () => {
    const success = vi.spyOn(ElMessage, 'success')
    const error = vi.spyOn(ElMessage, 'error')
    vi.mocked(webhookApi.test).mockResolvedValueOnce({ ok: true, httpStatus: 200, error: null, durationMs: 85 })
    const wrapper = await mountView()
    await click('push-test')
    expect(success).toHaveBeenCalledWith('测试成功：对方返回 200，耗时 85 毫秒')
    vi.mocked(webhookApi.test).mockResolvedValueOnce({ ok: false, httpStatus: null, error: 'BLOCKED_ADDRESS', durationMs: 1 })
    await click('push-test')
    expect(error).toHaveBeenCalledWith('测试失败：不允许推送到该地址')

    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValueOnce('cancel')
    wrapper.findComponent({ name: 'ElDropdown' }).vm.$emit('command', 'disable')
    await settle()
    expect(confirm.mock.calls[0][0]).toContain('重新启用后不补发')
    expect(webhookApi.disable).not.toHaveBeenCalled()
    confirm.mockResolvedValueOnce('confirm' as never)
    wrapper.findComponent({ name: 'ElDropdown' }).vm.$emit('command', 'disable')
    await settle()
    expect(webhookApi.disable).toHaveBeenCalledWith(1)
  })

  it('lists deliveries, shows the body and resends failed ones only', async () => {
    vi.mocked(webhookApi.list).mockResolvedValue([hook({ failed: 1 })])
    vi.mocked(webhookApi.deliveries).mockResolvedValue({
      items: [delivery(), delivery({ id: 8, status: 'SENT', error: null }), delivery({ id: 7, event: 'test' })],
      total: 3,
      page: 1,
      size: 20,
    })
    vi.mocked(webhookApi.delivery).mockResolvedValue({ delivery: delivery(), body: '{"event":"alarm.opened"}' })
    vi.mocked(webhookApi.resend).mockResolvedValue(delivery({ status: 'PENDING' }))
    await mountView()
    await click('push-records')
    expect(body()).toContain('告警开启')
    expect(body()).toContain('对方返回 503')
    expect(document.body.querySelectorAll('[data-test="resend"]')).toHaveLength(1)
    ;(document.body.querySelector('.el-drawer .el-table__expand-icon') as HTMLElement).click()
    await settle()
    expect(document.body.querySelector('[data-test="delivery-body"]')?.textContent).toContain('"event": "alarm.opened"')
    await click('resend')
    expect(webhookApi.resend).toHaveBeenCalledWith(1, 9)
  })

  it('keeps the filter when the parent refreshes the same push', async () => {
    vi.mocked(webhookApi.deliveries).mockResolvedValue({ items: [delivery()], total: 1, page: 1, size: 20 })
    const wrapper = mount(DeliveriesDrawer, { props: { modelValue: true, webhook: hook() }, global: { plugins: [ElementPlus] }, attachTo: document.body })
    await settle()
    wrapper.findComponent({ name: 'ElSelect' }).vm.$emit('update:modelValue', 'FAILED')
    await settle()
    const calls = vi.mocked(webhookApi.deliveries).mock.calls.length
    await wrapper.setProps({ webhook: hook({ pending: 5 }) })
    await settle()
    expect(webhookApi.deliveries).toHaveBeenCalledTimes(calls)
    expect(wrapper.findComponent({ name: 'ElSelect' }).props('modelValue')).toBe('FAILED')
  })

  it('switches to data forwarding and keeps the tab in the address', async () => {
    vi.mocked(dataForwardApi.list).mockResolvedValue([])
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('新建推送')
    wrapper.findComponent({ name: 'ElTabs' }).vm.$emit('update:modelValue', 'data')
    await settle()
    expect(wrapper.vm.$route.query.tab).toBe('data')
    expect(wrapper.text()).toContain('还没有数据转发')
    expect(wrapper.find('[data-test="push-create"]').text()).toBe('新建转发')
  })

  it('renders in English', async () => {
    vi.mocked(webhookApi.list).mockResolvedValue([hook({ onHandling: true, onPresence: true, severities: ['MAJOR'], health: 'FAILING', lastError: 'TIMEOUT' })])
    setLocale('en', { persist: false })
    await mountView()
    await click('push-create')
    expect(body()).toContain('Data Push')
    expect(body()).toContain('The receiver did not respond in time')
    expect(body()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
  })

  it('is only offered to tenant-level managers', () => {
    const base = { username: 'u', role: 'TENANT_ADMIN', tenantCode: 't' } as UserView
    const to = { meta: ROUTE_META.push }
    expect(accessRedirect(to, base)).toBeNull()
    expect(accessRedirect(to, { ...base, role: 'TENANT_VIEWER' })).toEqual({ name: 'home' })
    expect(accessRedirect(to, { ...base, authorizationEnforced: true, permissions: ['push.manage'], tenantPermissions: [] })).toEqual({ name: 'home' })
    expect(accessRedirect(to, { ...base, authorizationEnforced: true, permissions: [], tenantPermissions: ['push.manage'] })).toBeNull()
    const perms = { isPlatformAdmin: false, isImpersonating: true, canWrite: true, canManageUsers: true }
    const paths = (push: boolean) => menuGroupsFor(perms, false, false, false, false, false, push).flatMap((g) => g.items.map((i) => i.path))
    expect(paths(true)).toContain('/push')
    expect(paths(false)).not.toContain('/push')
  })
})
