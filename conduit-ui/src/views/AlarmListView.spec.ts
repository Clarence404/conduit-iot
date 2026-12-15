/**
 * AlarmListView 组件测试（V0.5-B spec 7）：默认筛选「活跃与待确认」、勾选后批量确认调用 ackAlarms 并刷新、
 * 只读身份没有确认按钮与勾选列、行级 canAck 为 false 时不可勾选、空状态引导「去配置规则」、点击行进入详情、可见时每 10 秒刷新。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import AlarmListView from './AlarmListView.vue'
import { ackAlarms, listAlarms } from '@/api/alarms'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { alarm, alarmPage } from './alarmTestData'

vi.mock('@/api/alarms', () => ({ listAlarms: vi.fn(), getAlarm: vi.fn(), ackAlarms: vi.fn() }))

async function mountView(user: Partial<UserView> = {}) {
  const router = createTestRouter()
  router.addRoute({ path: '/alarm-rules', name: 'alarm-rules', component: { template: '<div />' } })
  await router.push('/alarms')
  await router.isReady()
  const wrapper = mount(AlarmListView, {
    global: { plugins: [createTestPinia(user), router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, router }
}

describe('AlarmListView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(listAlarms).mockResolvedValue(alarmPage([alarm({ id: 1 }), alarm({ id: 2, deviceKey: 'dk2' })]))
    vi.mocked(ackAlarms).mockResolvedValue({ acked: [1, 2], alreadyAcked: [], skipped: [] })
  })
  afterEach(() => {
    vi.useRealTimers()
    document.body.innerHTML = ''
  })

  it('queries open and unacked alarms by default', async () => {
    await mountView()
    expect(listAlarms).toHaveBeenCalledWith(expect.objectContaining({ state: 'OPEN_OR_UNACKED', page: 1, size: 10 }))
  })

  it('acks the selected rows with a note and refreshes', async () => {
    const { wrapper } = await mountView()
    const before = vi.mocked(listAlarms).mock.calls.length
    // jsdom 下表头勾选框不触发表格的选择逻辑，直接发出表格的 selection-change
    wrapper.findComponent({ name: 'ElTable' }).vm.$emit('selection-change', [alarm({ id: 1 }), alarm({ id: 2 })])
    await settle()
    await wrapper.find('[data-test="batch-ack"]').trigger('click')
    await settle()
    const textarea = document.body.querySelector('.ack-dialog textarea') as HTMLTextAreaElement
    textarea.value = '已处理'
    textarea.dispatchEvent(new Event('input'))
    await settle()
    ;(document.body.querySelector('[data-test="ack-submit"]') as HTMLElement).click()
    await settle()
    expect(ackAlarms).toHaveBeenCalledWith([1, 2], '已处理')
    expect(vi.mocked(listAlarms).mock.calls.length).toBeGreaterThan(before)
  })

  it('hides the selection column and ack buttons for read-only users', async () => {
    const { wrapper } = await mountView({
      role: 'TENANT_VIEWER',
      authorizationEnforced: true,
      permissions: ['alarm.read'],
      tenantPermissions: [],
    })
    expect(wrapper.find('thead .el-checkbox').exists()).toBe(false)
    expect(wrapper.find('[data-test="batch-ack"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="row-ack"]').exists()).toBe(false)
  })

  it('disables selecting rows the caller cannot ack', async () => {
    vi.mocked(listAlarms).mockResolvedValue(alarmPage([alarm({ id: 1, canAck: false })]))
    const { wrapper } = await mountView()
    expect(wrapper.find('tbody .el-checkbox.is-disabled').exists()).toBe(true)
    expect(wrapper.find('[data-test="row-ack"]').exists()).toBe(false)
  })

  it('shows an empty state that leads to rule configuration', async () => {
    vi.mocked(listAlarms).mockResolvedValue(alarmPage([]))
    const { wrapper, router } = await mountView()
    const go = wrapper.find('[data-test="empty-rules"]')
    expect(go.text()).toContain('去配置规则')
    await go.trigger('click')
    await settle()
    expect(router.currentRoute.value.name).toBe('alarm-rules')
  })

  it('shows the rule entry for a caller holding rule.manage at tenant level only', async () => {
    vi.mocked(listAlarms).mockResolvedValue(alarmPage([]))
    const { wrapper } = await mountView({ authorizationEnforced: true, permissions: [], tenantPermissions: ['alarm.read', 'rule.manage'] })
    expect(wrapper.find('[data-test="empty-rules"]').exists()).toBe(true)
  })

  it('opens the detail page from the row', async () => {
    const { wrapper, router } = await mountView()
    await wrapper.find('[data-test="detail"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.name).toBe('alarm-detail')
    expect(router.currentRoute.value.params.id).toBe('1')
  })

  it('applies the state filter', async () => {
    const { wrapper } = await mountView()
    ;(wrapper.vm as unknown as { filters: { state: string } }).filters.state = 'ALL'
    await (wrapper.vm as unknown as { search: () => Promise<void> }).search()
    expect(listAlarms).toHaveBeenLastCalledWith(expect.objectContaining({ state: 'ALL', page: 1 }))
  })

  it('refreshes every 10 seconds while visible', async () => {
    vi.useFakeTimers()
    const router = createTestRouter()
    await router.push('/alarms')
    await router.isReady()
    mount(AlarmListView, { global: { plugins: [createTestPinia(), router, ElementPlus] }, attachTo: document.body })
    await vi.advanceTimersByTimeAsync(0)
    const first = vi.mocked(listAlarms).mock.calls.length
    await vi.advanceTimersByTimeAsync(10_100)
    expect(vi.mocked(listAlarms).mock.calls.length).toBeGreaterThan(first)
  })
})
