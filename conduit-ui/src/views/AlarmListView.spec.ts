/**
 * AlarmListView 组件测试（V0.5-B spec 7）：默认筛选「活跃与待确认」、勾选后批量确认调用 ackAlarms 并刷新、
 * 只读身份没有确认按钮与勾选列、行级 canAck 为 false 时不可勾选、空状态引导「去配置规则」、点击行进入详情、可见时每 10 秒刷新。
 * V0.6-B：「指派给我」切换同步 query assignee=me 并带入请求、进入时读 query、指派人列、手工关闭标签、
 * 勾选后出现批量确认 / 指派 / 关闭且结果提示「成功 N 条，跳过 M 条」与原因中文、只读身份没有批量处理。
 * 「导出 CSV」：按已应用的筛选（含 assignee）导出，超过 5 万行直接提示不发请求，服务端 EXPORT_TOO_LARGE 提示行数与上限。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElSelect } from 'element-plus'
import AlarmListView from './AlarmListView.vue'
import { ackAlarms, closeAlarms, listAlarms, tenantAlarmAssignees } from '@/api/alarms'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { alarm, alarmPage } from './alarmTestData'
import { exportAlarms } from '@/api/exports'
import { setLocale } from '@/i18n'
import { downloadBlob } from '@/utils/download'
import { AxiosError, AxiosHeaders } from 'axios'

vi.mock('@/api/exports', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/api/exports')>()),
  exportAlarms: vi.fn(),
}))
vi.mock('@/utils/download', () => ({ downloadBlob: vi.fn() }))

vi.mock('@/api/alarms', () => ({
  listAlarms: vi.fn(),
  getAlarm: vi.fn(),
  ackAlarms: vi.fn(),
  assignAlarms: vi.fn(),
  closeAlarms: vi.fn(),
  reopenAlarms: vi.fn(),
  alarmCandidates: vi.fn(),
  tenantAlarmAssignees: vi.fn(),
}))

async function mountView(user: Partial<UserView> = {}, path = '/alarms') {
  const router = createTestRouter()
  router.addRoute({ path: '/alarm-rules', name: 'alarm-rules', component: { template: '<div />' } })
  await router.push(path)
  await router.isReady()
  const wrapper = mount(AlarmListView, {
    global: { plugins: [createTestPinia(user), router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, router }
}

// 不卸载的话，切换语言时前面用例留下的页面会一起重新取数
enableAutoUnmount(afterEach)

describe('AlarmListView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(listAlarms).mockResolvedValue(alarmPage([alarm({ id: 1 }), alarm({ id: 2, deviceKey: 'dk2' })]))
    vi.mocked(ackAlarms).mockResolvedValue({ acked: [1, 2], alreadyAcked: [], skipped: [] })
    vi.mocked(tenantAlarmAssignees).mockResolvedValue([{ username: 'ops', displayName: '运维小王' }])
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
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

  it('switches to 指派给我 and syncs the query', async () => {
    const { wrapper, router } = await mountView()
    await wrapper.find('[data-test="assignee-quick"] input[value="me"]').trigger('change')
    await settle()
    expect(listAlarms).toHaveBeenLastCalledWith(expect.objectContaining({ assignee: 'me', page: 1 }))
    expect(router.currentRoute.value.query.assignee).toBe('me')
    await wrapper.find('[data-test="assignee-quick"] input[value=""]').trigger('change')
    await settle()
    expect(vi.mocked(listAlarms).mock.lastCall?.[0]).not.toHaveProperty('assignee')
    expect(router.currentRoute.value.query.assignee).toBeUndefined()
  })

  it('reads assignee from the query when opened from the badge', async () => {
    const { router } = await mountView({}, '/alarms?assignee=me')
    expect(listAlarms).toHaveBeenCalledWith(expect.objectContaining({ assignee: 'me', page: 1 }))
    await router.push('/alarms?assignee=none')
    await settle()
    expect(listAlarms).toHaveBeenLastCalledWith(expect.objectContaining({ assignee: 'none', page: 1 }))
  })

  it('selects neither quick button for none or a username', async () => {
    const { wrapper, router } = await mountView({}, '/alarms?assignee=none')
    const checked = () => wrapper.findAll('[data-test="assignee-quick"] .el-radio-button.is-active').map((b) => b.text())
    expect(checked()).toEqual([])
    await router.push('/alarms?assignee=ops')
    await settle()
    expect(checked()).toEqual([])
    await router.push('/alarms?assignee=me')
    await settle()
    expect(checked()).toEqual(['指派给我'])
    await router.push('/alarms')
    await settle()
    expect(checked()).toEqual(['全部'])
  })

  it('applies only the assignee change from the quick toggle', async () => {
    const { wrapper } = await mountView()
    const vm = wrapper.vm as unknown as { filters: { state: string; deviceKey: string }; search: () => Promise<void> }
    vm.filters.state = 'ALL'
    await vm.search()
    // 筛选栏里改了但没点「查询」的条件不随快捷切换生效
    vm.filters.deviceKey = 'dk-unapplied'
    vm.filters.state = 'CLOSED'
    await wrapper.find('[data-test="assignee-quick"] input[value="me"]').trigger('change')
    await settle()
    const last = vi.mocked(listAlarms).mock.lastCall?.[0]
    expect(last).toEqual(expect.objectContaining({ state: 'ALL', assignee: 'me', page: 1 }))
    expect(last).not.toHaveProperty('deviceKey')
  })

  it('re-fetches all candidates when the assignee dropdown opens after a keyword search', async () => {
    vi.useFakeTimers()
    const { wrapper } = await mountView()
    const select = wrapper.findAllComponents(ElSelect).find((c) => c.attributes('data-test') === 'assignee-filter')!
    select.vm.$emit('visible-change', true)
    await vi.advanceTimersByTimeAsync(0)
    expect(tenantAlarmAssignees).toHaveBeenLastCalledWith(undefined)
    ;(select.props('remoteMethod') as (q: string) => void)('运维')
    await vi.advanceTimersByTimeAsync(350)
    expect(tenantAlarmAssignees).toHaveBeenLastCalledWith('运维')
    const before = vi.mocked(tenantAlarmAssignees).mock.calls.length
    select.vm.$emit('visible-change', true)
    await vi.advanceTimersByTimeAsync(0)
    expect(vi.mocked(tenantAlarmAssignees).mock.calls.length).toBe(before + 1)
    expect(tenantAlarmAssignees).toHaveBeenLastCalledWith(undefined)
  })

  it('shows the assignee column and the manual close tag', async () => {
    vi.mocked(listAlarms).mockResolvedValue(
      alarmPage([
        alarm({ id: 1 }),
        // 从待确认手工关闭：恢复原因来自规则，不是 MANUAL，但有关闭人
        alarm({ id: 2, state: 'CLOSED', status: 'RECOVERED', recoverReason: '已恢复', closedByName: '管理员', assignee: { username: 'ops', displayName: '运维小王' } }),
        // 手工关闭后又重新打开：recoverReason 仍为 MANUAL，但关闭人已清空
        alarm({ id: 3, state: 'UNACKED', status: 'RECOVERED', recoverReason: 'MANUAL', closedByName: null }),
      ]),
    )
    const { wrapper } = await mountView()
    const cells = wrapper.findAll('[data-test="assignee-cell"]').map((c) => c.text())
    expect(cells).toEqual(['—', '运维小王', '—'])
    const tags = wrapper.findAll('tbody tr').map((r) => r.find('[data-test="manual-tag"]').exists())
    expect(tags).toEqual([false, true, false])
  })

  it('shows batch handling only after selection', async () => {
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="batch-assign"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="batch-close"]').exists()).toBe(false)
    wrapper.findComponent({ name: 'ElTable' }).vm.$emit('selection-change', [alarm({ id: 1 })])
    await settle()
    expect(wrapper.find('[data-test="batch-ack"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="batch-assign"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="batch-close"]').exists()).toBe(true)
  })

  it('closes the selected rows and reports skipped reasons in Chinese', async () => {
    const warning = vi.spyOn(ElMessage, 'success')
    vi.mocked(closeAlarms).mockResolvedValue({ changed: [1], unchanged: [], skipped: [{ id: 2, reason: 'NOT_FOUND' }] })
    const { wrapper } = await mountView()
    wrapper.findComponent({ name: 'ElTable' }).vm.$emit('selection-change', [alarm({ id: 1 }), alarm({ id: 2 })])
    await settle()
    await wrapper.find('[data-test="batch-close"]').trigger('click')
    await settle()
    const textarea = document.body.querySelector('.handle-dialog textarea') as HTMLTextAreaElement
    textarea.value = '误报'
    textarea.dispatchEvent(new Event('input'))
    await settle()
    ;(document.body.querySelector('[data-test="handle-submit"]') as HTMLElement).click()
    await settle()
    expect(closeAlarms).toHaveBeenCalledWith([1, 2], '误报')
    expect(warning).toHaveBeenCalledWith('成功 1 条，跳过 1 条（不存在或无权 1 条）')
  })

  it('opens batch assign with tenant-level candidates', async () => {
    const { wrapper } = await mountView()
    wrapper.findComponent({ name: 'ElTable' }).vm.$emit('selection-change', [alarm({ id: 1 }), alarm({ id: 2 })])
    await settle()
    await wrapper.find('[data-test="batch-assign"]').trigger('click')
    await settle()
    expect(document.body.querySelector('.assign-dialog')).not.toBeNull()
    expect(tenantAlarmAssignees).toHaveBeenCalled()
  })

  it('lets acked but open alarms be selected for assign and close', async () => {
    vi.mocked(listAlarms).mockResolvedValue(alarmPage([alarm({ id: 1, ackedAt: '2026-12-11T02:00:00Z' }), alarm({ id: 2, state: 'CLOSED' })]))
    const { wrapper } = await mountView()
    const boxes = wrapper.findAll('tbody .el-checkbox')
    expect(boxes[0].classes()).not.toContain('is-disabled')
    expect(boxes[1].classes()).toContain('is-disabled')
  })

  describe('export CSV', () => {
    const file = { blob: new Blob(['a']), filename: '告警-20261216093000.csv', partial: false }

    it('exports with the applied filters only', async () => {
      vi.mocked(exportAlarms).mockResolvedValue(file)
      const { wrapper } = await mountView({}, '/alarms?assignee=me')
      // 筛选栏改了级别但未点查询
      ;(wrapper.vm as unknown as { filters: { severity: string } }).filters.severity = 'CRITICAL'
      await wrapper.find('[data-test="alarm-export"]').trigger('click')
      await settle()
      expect(exportAlarms).toHaveBeenCalledWith({ state: 'OPEN_OR_UNACKED', assignee: 'me' })
      expect(downloadBlob).toHaveBeenCalledWith(file.blob, '告警-20261216093000.csv')
    })

    it('rejects locally over 50,000 rows', async () => {
      vi.mocked(listAlarms).mockResolvedValue({ ...alarmPage([alarm({ id: 1 })]), total: 60_000 })
      const warn = vi.spyOn(ElMessage, 'warning')
      const { wrapper } = await mountView()
      await wrapper.find('[data-test="alarm-export"]').trigger('click')
      await settle()
      expect(exportAlarms).not.toHaveBeenCalled()
      expect(warn).toHaveBeenCalledWith('超过导出上限（共 60,000 行，上限 50,000 行），请缩小范围')
    })

    it('shows the server row count when the export is too large', async () => {
      const config = { headers: new AxiosHeaders() }
      vi.mocked(exportAlarms).mockRejectedValue(new AxiosError('x', 'ERR', config, null, {
        status: 400, statusText: '', headers: {}, config,
        data: { code: 'EXPORT_TOO_LARGE', detail: 'd', total: 50_002, limit: 50_000 },
      }))
      const error = vi.spyOn(ElMessage, 'error')
      const { wrapper } = await mountView()
      await wrapper.find('[data-test="alarm-export"]').trigger('click')
      await settle()
      expect(error).toHaveBeenCalledWith('超过导出上限（共 50,002 行，上限 50,000 行），请缩小范围')
    })
  })
})

describe('AlarmListView in English', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setLocale('en', { persist: false })
    vi.mocked(listAlarms).mockResolvedValue(
      alarmPage([
        alarm({ id: 1, severity: 'CRITICAL' }),
        alarm({ id: 2, severity: 'MAJOR', state: 'CLOSED', closedByName: 'ops' }),
        alarm({ id: 3, severity: 'MINOR', state: 'UNACKED' }),
      ]),
    )
    vi.mocked(tenantAlarmAssignees).mockResolvedValue([])
    vi.mocked(closeAlarms).mockResolvedValue({ changed: [1], unchanged: [], skipped: [{ id: 2, reason: 'CLOSED' }] })
  })
  afterEach(() => {
    vi.restoreAllMocks()
    document.body.innerHTML = ''
  })

  it('renders the page, severities and states in English', async () => {
    const { wrapper } = await mountView()
    const text = wrapper.text()
    for (const s of ['Alarm Center', 'Critical', 'Major', 'Minor', 'Active', 'Closed manually', 'Unacknowledged', 'Threshold duration', 'Assigned to me', 'Export CSV']) {
      expect(text).toContain(s)
    }
  })

  it('widens the status column and the state filter in English only', async () => {
    const statusWidth = (w: Awaited<ReturnType<typeof mountView>>['wrapper']) =>
      w.findAllComponents({ name: 'ElTableColumn' }).find((c) => c.props('label') === w.vm.$t('common.status'))?.props('width')
    const { wrapper } = await mountView()
    expect(statusWidth(wrapper)).toBe(200)
    expect(wrapper.findComponent(ElSelect).classes()).toContain('wide')
    wrapper.unmount()
    setLocale('zh-CN', { persist: false })
    const zh = (await mountView()).wrapper
    expect(statusWidth(zh)).toBe(110)
    expect(zh.findComponent(ElSelect).classes()).not.toContain('wide')
  })

  it('summarises a batch close in English', async () => {
    const success = vi.spyOn(ElMessage, 'success')
    const { wrapper } = await mountView()
    wrapper.findComponent({ name: 'ElTable' }).vm.$emit('selection-change', [alarm({ id: 1 }), alarm({ id: 2 })])
    await settle()
    await wrapper.find('[data-test="batch-close"]').trigger('click')
    await settle()
    const textarea = document.body.querySelector('.handle-dialog textarea') as HTMLTextAreaElement
    expect(textarea.placeholder).toBe('Reason for closing (required)')
    textarea.value = 'done'
    textarea.dispatchEvent(new Event('input'))
    await settle()
    ;(document.body.querySelector('[data-test="handle-submit"]') as HTMLElement).click()
    await settle()
    expect(success).toHaveBeenCalledWith('1 succeeded, 1 skipped (Already closed: 1)')
  })

  it('renders the ack and assign dialogs in English', async () => {
    const { wrapper } = await mountView()
    wrapper.findComponent({ name: 'ElTable' }).vm.$emit('selection-change', [alarm({ id: 1 }), alarm({ id: 3 })])
    await settle()
    await wrapper.find('[data-test="batch-ack"]').trigger('click')
    await wrapper.find('[data-test="batch-assign"]').trigger('click')
    await settle()
    expect(document.body.querySelector('.ack-dialog')!.textContent).toContain('Alarms to acknowledge: 2')
    expect(document.body.querySelector('.assign-dialog')!.textContent).toContain('Alarms to assign: 2')
    expect(document.body.querySelector('.ack-dialog')!.textContent).not.toMatch(/[\u4e00-\u9fff]/)
    expect(document.body.querySelector('.assign-dialog')!.textContent).not.toMatch(/[\u4e00-\u9fff]/)
  })
})
