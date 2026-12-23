/**
 * ReportListView 组件测试（V0.6-C spec 11）：筛选（关键字、类型、启用）写入 query 并带入请求、进入时从 query 恢复；
 * 频率列文案、下次运行相对时间、上次运行状态标签与原因中文、停用原因提示；只读身份隐藏新建、编辑 / 立即运行 / 删除与开关
 * （开关显示为只读标签）；空状态引导新建与首次加载骨架屏；立即运行与删除带确认。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus, { ElMessageBox } from 'element-plus'
import ReportListView from './ReportListView.vue'
import { setLocale } from '@/i18n'
import {
  deleteReportSchedule,
  disableReportSchedule,
  enableReportSchedule,
  listReportSchedules,
  runReportNow,
} from '@/api/reports'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { run, schedule } from './reportTestData'

vi.mock('@/api/reports', () => ({
  listReportSchedules: vi.fn(),
  getReportSchedule: vi.fn(),
  createReportSchedule: vi.fn(),
  updateReportSchedule: vi.fn(),
  deleteReportSchedule: vi.fn(),
  enableReportSchedule: vi.fn(),
  disableReportSchedule: vi.fn(),
  runReportNow: vi.fn(),
  reportRecipientCandidates: vi.fn().mockResolvedValue([]),
}))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') } }
})
vi.mock('@/api/organization', () => ({
  organizationApi: { tree: vi.fn().mockResolvedValue({ nodes: [], nodeCount: 0 }) },
  projectApi: { list: vi.fn() },
  siteApi: { list: vi.fn().mockResolvedValue([]) },
  assetApi: { list: vi.fn() },
}))

const mounted: VueWrapper[] = []

async function mountList(user: Partial<UserView> = {}, path = '/reports') {
  const router = createTestRouter()
  await router.push(path)
  await router.isReady()
  const wrapper = mount(ReportListView, {
    global: { plugins: [createTestPinia(user), router, ElementPlus] },
    attachTo: document.body,
  })
  mounted.push(wrapper)
  await settle()
  return { wrapper, router }
}

const READ_ONLY: Partial<UserView> = { authorizationEnforced: true, permissions: ['report.read'], tenantPermissions: ['report.read'] }

describe('ReportListView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(listReportSchedules).mockResolvedValue({ items: [schedule()], total: 1, page: 1, size: 10 })
  })

  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
  })

  it('lists schedules 10 per page with frequency text and next run as relative time', async () => {
    const { wrapper } = await mountList()
    expect(listReportSchedules).toHaveBeenCalledWith({ page: 1, size: 10 })
    const text = wrapper.find('.el-table__body').text()
    expect(text).toContain('告警周报')
    expect(text).toContain('告警汇总')
    expect(text).toContain('全租户')
    expect(text).toContain('每周一 08:00 · Asia/Shanghai')
    const next = wrapper.find('[data-test="next-run"] .relative-time')
    expect(next.exists()).toBe(true)
    expect(next.attributes('title')).toBeTruthy()
  })

  it('writes filters to the query and the request, and restores them on entry', async () => {
    const { wrapper, router } = await mountList()
    const vm = wrapper.vm as unknown as { filters: { keyword: string; type: string; enabled: string }; search(): Promise<void> }
    vm.filters.keyword = ' 周报 '
    vm.filters.type = 'TELEMETRY'
    vm.filters.enabled = 'false'
    await vm.search()
    await settle()
    expect(listReportSchedules).toHaveBeenLastCalledWith({ keyword: '周报', type: 'TELEMETRY', enabled: false, page: 1, size: 10 })
    expect(router.currentRoute.value.query).toEqual({ keyword: '周报', type: 'TELEMETRY', enabled: 'false' })

    vi.mocked(listReportSchedules).mockClear()
    await mountList({}, '/reports?keyword=月报&type=ALARM_SUMMARY&enabled=true')
    expect(listReportSchedules).toHaveBeenCalledWith({ keyword: '月报', type: 'ALARM_SUMMARY', enabled: true, page: 1, size: 10 })
  })

  it('shows the last run state tag with the reason in Chinese', async () => {
    vi.mocked(listReportSchedules).mockResolvedValue({
      items: [
        schedule({ lastRun: { id: 5, state: 'SENT', reason: 'NO_RECIPIENTS', periodLabel: '2026-12-15', createdAt: '2026-12-16T00:00:00Z' } }),
        schedule({ id: 2, name: '设备日报', lastRun: { id: 6, state: 'FAILED', reason: 'QUERY_ERROR', periodLabel: '2026-12-15', createdAt: '2026-12-16T00:00:00Z' } }),
      ],
      total: 2, page: 1, size: 10,
    })
    const { wrapper } = await mountList()
    const text = wrapper.find('.el-table__body').text()
    expect(text).toContain('已发送')
    expect(text).toContain('没有收件人')
    expect(text).toContain('失败')
    expect(text).toContain('查询被拒绝')
  })

  it('shows the disabled reason as a hint', async () => {
    vi.mocked(listReportSchedules).mockResolvedValue({
      items: [schedule({ enabled: false, disabledReason: 'NO_OWNER', nextRunAt: null })], total: 1, page: 1, size: 10,
    })
    const { wrapper } = await mountList()
    expect(wrapper.find('[data-test="disabled-reason"]').text()).toContain('演示计划，启用后以启用者为负责人')
  })

  it('read-only identities see no create, no row actions and a read-only enabled tag', async () => {
    vi.mocked(listReportSchedules).mockResolvedValue({
      items: [schedule({ permissions: { manage: false, download: true } })], total: 1, page: 1, size: 10,
    })
    const { wrapper } = await mountList(READ_ONLY)
    expect(wrapper.find('[data-test="create"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="run"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(false)
    expect(wrapper.find('.el-table__body .el-switch').exists()).toBe(false)
    expect(wrapper.find('[data-test="enabled-tag"]').text()).toBe('已启用')
  })

  it('managers see create, row actions and the switch', async () => {
    const { wrapper } = await mountList()
    expect(wrapper.find('[data-test="create"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="edit"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="run"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(true)
    expect(wrapper.find('.el-table__body .el-switch').exists()).toBe(true)
  })

  it('toggles enabled with enable / disable', async () => {
    vi.mocked(disableReportSchedule).mockResolvedValue(schedule({ enabled: false }))
    vi.mocked(enableReportSchedule).mockResolvedValue(schedule())
    const { wrapper } = await mountList()
    const vm = wrapper.vm as unknown as { toggle(row: unknown, on: boolean): Promise<void> }
    await vm.toggle(schedule(), false)
    expect(disableReportSchedule).toHaveBeenCalledWith(1)
    await vm.toggle(schedule({ enabled: false }), true)
    expect(ElMessageBox.confirm).toHaveBeenCalledWith(expect.stringContaining('以你的权限生成'), expect.anything(), expect.anything())
    expect(enableReportSchedule).toHaveBeenCalledWith(1)
  })

  it('runs now and deletes after confirmation', async () => {
    vi.mocked(runReportNow).mockResolvedValue(run({ state: 'PENDING', trigger: 'MANUAL' }))
    vi.mocked(deleteReportSchedule).mockResolvedValue(undefined)
    const { wrapper } = await mountList()
    await wrapper.find('[data-test="run"]').trigger('click')
    await settle()
    expect(ElMessageBox.confirm).toHaveBeenCalledWith(expect.stringContaining('全部收件人'), expect.anything(), expect.anything())
    expect(runReportNow).toHaveBeenCalledWith(1)
    await wrapper.find('[data-test="delete"]').trigger('click')
    await settle()
    expect(ElMessageBox.confirm).toHaveBeenCalledWith(expect.stringContaining('运行记录与文件一并删除'), expect.anything(), expect.anything())
    expect(deleteReportSchedule).toHaveBeenCalledWith(1)
  })

  it('shows a skeleton before the first load and an empty state that guides create', async () => {
    let resolve!: (v: unknown) => void
    vi.mocked(listReportSchedules).mockReturnValue(new Promise((r) => (resolve = r)) as never)
    const router = createTestRouter()
    await router.push('/reports')
    const wrapper = mount(ReportListView, { global: { plugins: [createTestPinia(), router, ElementPlus] }, attachTo: document.body })
    mounted.push(wrapper)
    await wrapper.vm.$nextTick()
    expect(wrapper.find('.el-skeleton').exists()).toBe(true)
    resolve({ items: [], total: 0, page: 1, size: 10 })
    await settle()
    const empty = wrapper.find('.el-empty')
    expect(empty.text()).toContain('还没有报表')
    expect(empty.find('[data-test="empty-create"]').exists()).toBe(true)
  })

  it('renders in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(listReportSchedules).mockResolvedValue({
      items: [
        schedule({ lastRun: { id: 5, state: 'SENT', reason: 'NO_RECIPIENTS', periodLabel: '2026-12-15', createdAt: '2026-12-16T00:00:00Z' } }),
        schedule({ id: 2, frequency: 'DAILY', weekday: null, enabled: false, disabledReason: 'OWNER_DISABLED' }),
      ],
      total: 2, page: 1, size: 10,
    })
    const { wrapper } = await mountList()
    const text = wrapper.text()
    for (const s of ['Reports', 'New report', 'Alarm summary', 'Entire tenant', 'Weekly on Monday 08:00 · Asia/Shanghai', 'Daily 08:00 · Asia/Shanghai',
      'Sent', 'No recipients', 'The owner is disabled', 'Run now', 'Delete']) {
      expect(text).toContain(s)
    }
    await wrapper.find('[data-test="run"]').trigger('click')
    await settle()
    expect(ElMessageBox.confirm).toHaveBeenCalledWith(expect.stringContaining('all recipients'), 'Run now',
      expect.objectContaining({ confirmButtonText: 'Run now', cancelButtonText: 'Cancel' }))
  })

})
