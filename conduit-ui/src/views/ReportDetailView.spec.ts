/**
 * ReportDetailView 组件测试（V0.6-C spec 11）：定义卡片与面包屑名称；运行记录状态与原因中文、触发方式；「下载」只依据服务端
 * canDownload 显示（含发送失败但有内容的 FAILED(SEND_ERROR)）并经 Blob 下载；有未结束的运行且页面可见时每 5 秒刷新、全部结束后停止、页面隐藏时不刷新；
 * 邮件通道未配置的提示；立即运行与删除的确认文案；只读身份隐藏写操作。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus, { ElMessageBox } from 'element-plus'
import ReportDetailView from './ReportDetailView.vue'
import { setLocale } from '@/i18n'
import {
  deleteReportSchedule,
  downloadReportRun,
  getReportSchedule,
  listReportRuns,
  runReportNow,
  type ReportRun,
} from '@/api/reports'
import { downloadBlob } from '@/utils/download'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { run, schedule } from './reportTestData'

vi.mock('@/api/reports', () => ({
  getReportSchedule: vi.fn(),
  listReportRuns: vi.fn(),
  createReportSchedule: vi.fn(),
  updateReportSchedule: vi.fn(),
  deleteReportSchedule: vi.fn(),
  enableReportSchedule: vi.fn(),
  disableReportSchedule: vi.fn(),
  runReportNow: vi.fn(),
  downloadReportRun: vi.fn(),
  reportRecipientCandidates: vi.fn().mockResolvedValue([]),
}))
vi.mock('@/utils/download', () => ({ downloadBlob: vi.fn() }))
const setName = vi.fn()
vi.mock('@/composables/useBreadcrumb', () => ({ useBreadcrumb: () => ({ setName }) }))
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

function page(items: ReportRun[], channelConfigured = true) {
  return { items, total: items.length, page: 1, size: 10, channelConfigured }
}

async function mountDetail(user: Partial<UserView> = {}) {
  const router = createTestRouter()
  await router.push('/reports/1')
  await router.isReady()
  const wrapper = mount(ReportDetailView, {
    props: { id: '1' },
    global: { plugins: [createTestPinia(user), router, ElementPlus] },
    attachTo: document.body,
  })
  mounted.push(wrapper)
  await settle()
  return { wrapper, router }
}

function setHidden(hidden: boolean) {
  Object.defineProperty(document, 'hidden', { value: hidden, configurable: true })
}

describe('ReportDetailView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setHidden(false)
    vi.mocked(getReportSchedule).mockResolvedValue(schedule())
    vi.mocked(listReportRuns).mockResolvedValue(page([run()]))
  })

  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
    vi.useRealTimers()
    setHidden(false)
  })

  it('shows the definition card and runs 10 per page', async () => {
    const { wrapper } = await mountDetail()
    expect(getReportSchedule).toHaveBeenCalledWith(1)
    expect(listReportRuns).toHaveBeenCalledWith(1, 1, 10)
    const card = wrapper.find('[data-test="definition"]').text()
    expect(card).toContain('告警汇总')
    expect(card).toContain('每周一 08:00 · Asia/Shanghai')
    expect(card).toContain('admin')
    expect(card).toContain('张三')
    // 面包屑「概览 / 报表 / 告警周报」与标题「告警周报 · Conduit」由 useBreadcrumb 的对象名称生成
    expect(setName).toHaveBeenCalledWith('告警周报')
  })

  it('shows run states, reasons and triggers in Chinese', async () => {
    vi.mocked(listReportRuns).mockResolvedValue(page([
      run({ id: 1, state: 'PENDING', canDownload: false, generatedAt: null }),
      run({ id: 2, state: 'GENERATING', canDownload: false }),
      run({ id: 3, state: 'READY' }),
      run({ id: 4, state: 'SENT', trigger: 'MANUAL', triggeredByName: '李四' }),
      run({ id: 5, state: 'FAILED', reason: 'QUERY_ERROR', canDownload: false }),
      run({ id: 6, state: 'SKIPPED', reason: 'OWNER_NO_ACCESS', canDownload: false }),
    ]))
    const { wrapper } = await mountDetail()
    const text = wrapper.find('[data-test="runs"] .el-table__body').text()
    for (const s of ['等待生成', '生成中', '待发送', '已发送', '失败', '已跳过', '查询被拒绝', '负责人已无权限', '定时', '手动 · 李四']) {
      expect(text).toContain(s)
    }
  })

  it('shows download exactly when canDownload, and downloads as a blob', async () => {
    vi.mocked(listReportRuns).mockResolvedValue(page([
      run({ id: 1, state: 'SENT' }),
      run({ id: 2, state: 'READY' }),
      run({ id: 3, state: 'SKIPPED', reason: 'MAIL_EXPIRED' }),
      run({ id: 4, state: 'SENT', canDownload: false }),
      run({ id: 5, state: 'FAILED', reason: 'TOO_LARGE', canDownload: false }),
      // 发送重试耗尽但有内容：服务端给 canDownload，照常显示「下载」
      run({ id: 6, state: 'FAILED', reason: 'SEND_ERROR', canDownload: true }),
    ]))
    const { wrapper } = await mountDetail()
    const rows = wrapper.findAll('[data-test="runs"] .el-table__body tr')
    expect(rows.map((r) => r.find('[data-test="download"]').exists())).toEqual([true, true, true, false, false, true])

    const blob = new Blob(['a'])
    vi.mocked(downloadReportRun).mockResolvedValue({ blob, filename: '告警周报-2026-12-15.csv', partial: false })
    await rows[0].find('[data-test="download"]').trigger('click')
    await settle()
    expect(downloadReportRun).toHaveBeenCalledWith(1)
    expect(downloadBlob).toHaveBeenCalledWith(blob, '告警周报-2026-12-15.csv')
  })

  it('refreshes every 5 seconds while a run is unfinished and stops when all finish', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    vi.mocked(listReportRuns)
      .mockResolvedValueOnce(page([run({ state: 'GENERATING', canDownload: false })]))
      .mockResolvedValueOnce(page([run({ state: 'SENT' })]))
    await mountDetail()
    expect(listReportRuns).toHaveBeenCalledTimes(1)
    vi.advanceTimersByTime(4_900)
    await settle()
    expect(listReportRuns).toHaveBeenCalledTimes(1)
    vi.advanceTimersByTime(200)
    await settle()
    expect(listReportRuns).toHaveBeenCalledTimes(2)
    vi.advanceTimersByTime(20_000)
    await settle()
    expect(listReportRuns).toHaveBeenCalledTimes(2)
  })

  it('does not refresh while the page is hidden and resumes when visible again', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    vi.mocked(listReportRuns).mockResolvedValue(page([run({ state: 'PENDING', canDownload: false })]))
    await mountDetail()
    setHidden(true)
    document.dispatchEvent(new Event('visibilitychange'))
    vi.advanceTimersByTime(20_000)
    await settle()
    expect(listReportRuns).toHaveBeenCalledTimes(1)
    setHidden(false)
    document.dispatchEvent(new Event('visibilitychange'))
    await settle()
    expect(listReportRuns).toHaveBeenCalledTimes(2)
  })

  it('warns when the mail channel is not configured', async () => {
    vi.mocked(listReportRuns).mockResolvedValue(page([run({ state: 'READY' })], false))
    const { wrapper } = await mountDetail()
    expect(wrapper.text()).toContain('邮件通道未配置，报表只生成、不发送')
  })

  it('confirms run now (mails all recipients) and delete (runs and files removed)', async () => {
    vi.mocked(runReportNow).mockResolvedValue(run({ state: 'PENDING', trigger: 'MANUAL' }))
    vi.mocked(deleteReportSchedule).mockResolvedValue(undefined)
    const { wrapper, router } = await mountDetail()
    await wrapper.find('[data-test="run"]').trigger('click')
    await settle()
    expect(ElMessageBox.confirm).toHaveBeenCalledWith(expect.stringContaining('全部收件人'), expect.anything(), expect.anything())
    expect(runReportNow).toHaveBeenCalledWith(1)
    await wrapper.find('[data-test="delete"]').trigger('click')
    await settle()
    expect(ElMessageBox.confirm).toHaveBeenCalledWith(expect.stringContaining('运行记录与文件一并删除'), expect.anything(), expect.anything())
    expect(deleteReportSchedule).toHaveBeenCalledWith(1)
    expect(router.currentRoute.value.name).toBe('reports')
  })

  it('hides write actions for read-only identities and shows the disabled reason', async () => {
    vi.mocked(getReportSchedule).mockResolvedValue(schedule({ enabled: false, disabledReason: 'OWNER_DISABLED', permissions: { manage: false, download: true } }))
    const { wrapper } = await mountDetail({ authorizationEnforced: true, permissions: ['report.read'], tenantPermissions: ['report.read'] })
    for (const t of ['edit', 'toggle', 'run', 'delete']) {
      expect(wrapper.find(`[data-test="${t}"]`).exists()).toBe(false)
    }
    expect(wrapper.find('[data-test="definition"]').text()).toContain('负责人已停用')
  })

  it('renders the definition and runs in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(getReportSchedule).mockResolvedValue(schedule({ params: { severities: ['CRITICAL', 'MINOR'] } }))
    vi.mocked(listReportRuns).mockResolvedValue(page([
      run({ id: 1, state: 'READY' }),
      run({ id: 2, state: 'FAILED', reason: 'QUERY_ERROR', trigger: 'MANUAL', triggeredByName: '李四', canDownload: false }),
    ], false))
    const { wrapper } = await mountDetail()
    const text = wrapper.text()
    for (const s of ['Critical, Minor', 'Weekly on Monday', 'Recipients', 'Run history', 'Pending delivery', 'Failed', 'The query was rejected',
      'Scheduled', 'Manual · 李四', 'Download', 'The mail channel is not configured', 'Disable', 'Edit']) {
      expect(text).toContain(s)
    }
  })

})
