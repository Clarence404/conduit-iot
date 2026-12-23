/**
 * BatchJobListView 组件测试：状态标签与暂停原因文案、进度条分色、只读身份隐藏控制按钮（细粒度授权下按行权限）、
 * 暂停 / 继续 / 取消调用接口（取消确认框提示已下发的设备不会撤回）、空状态引导新建。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessageBox } from 'element-plus'
import BatchJobListView from './BatchJobListView.vue'
import { batchJobApi } from '@/api/batchJobs'
import { setLocale } from '@/i18n'
import type { Role, UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { counts, job } from './batchTestData'

vi.mock('@/api/batchJobs', () => ({
  batchJobApi: { preview: vi.fn(), create: vi.fn(), list: vi.fn(), get: vi.fn(), items: vi.fn(), pause: vi.fn(), resume: vi.fn(), cancel: vi.fn() },
}))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') } }
})

async function mountView(user: Partial<UserView> = {}, role: Role = 'TENANT_ADMIN') {
  const router = createTestRouter()
  await router.push('/batch-jobs')
  await router.isReady()
  const wrapper = mount(BatchJobListView, {
    global: { plugins: [createTestPinia({ role, ...user }), router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, router }
}

function page(items = [job()]) {
  return { items, total: items.length, page: 1, size: 10 }
}

describe('BatchJobListView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(batchJobApi.list).mockResolvedValue(page())
  })
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('loads the first page with 10 rows', async () => {
    await mountView()
    expect(batchJobApi.list).toHaveBeenCalledWith(1, 10, {})
  })

  it('shows state labels and the pause reason', async () => {
    vi.mocked(batchJobApi.list).mockResolvedValue(
      page([
        job({ id: 1, state: 'RUNNING' }),
        job({ id: 2, state: 'PAUSED', pauseReason: 'CANARY' }),
        job({ id: 3, state: 'PAUSED', pauseReason: 'THRESHOLD' }),
        job({ id: 4, state: 'COMPLETED' }),
        job({ id: 5, state: 'CANCELLED' }),
        job({ id: 6, state: 'EXPIRED' }),
      ]),
    )
    const { wrapper } = await mountView()
    const tags = wrapper.findAll('[data-test="state-tag"]').map((t) => t.text())
    expect(tags).toEqual(['运行中', '已暂停（灰度）', '已暂停（失败率超阈值）', '已完成', '已取消', '已到期'])
  })

  it('renders progress segments in separate colours sized by share', async () => {
    vi.mocked(batchJobApi.list).mockResolvedValue(
      page([job({ counts: counts({ pending: 0, succeeded: 60, failed: 20, unknown: 10, skipped: 10 }) })]),
    )
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="seg-succeeded"]').attributes('style')).toContain('width: 60%')
    expect(wrapper.find('[data-test="seg-failed"]').attributes('style')).toContain('width: 20%')
    expect(wrapper.find('[data-test="seg-unknown"]').classes()).toContain('unknown')
    expect(wrapper.find('[data-test="seg-skipped"]').classes()).toContain('skipped')
  })

  it('shows control buttons by state for managers', async () => {
    vi.mocked(batchJobApi.list).mockResolvedValue(
      page([job({ id: 1, state: 'RUNNING' }), job({ id: 2, state: 'PAUSED', pauseReason: 'MANUAL' }), job({ id: 3, state: 'COMPLETED' })]),
    )
    const { wrapper } = await mountView()
    const rows = wrapper.findAll('tbody tr')
    expect(rows[0].find('[data-test="pause"]').exists()).toBe(true)
    expect(rows[0].find('[data-test="resume"]').exists()).toBe(false)
    expect(rows[1].find('[data-test="resume"]').exists()).toBe(true)
    expect(rows[1].find('[data-test="cancel"]').exists()).toBe(true)
    expect(rows[2].find('[data-test="pause"]').exists()).toBe(false)
    expect(rows[2].find('[data-test="cancel"]').exists()).toBe(false)
    expect(rows[2].find('[data-test="detail"]').exists()).toBe(true)
  })

  it('hides write buttons for read-only users but keeps details', async () => {
    const { wrapper } = await mountView({}, 'TENANT_VIEWER')
    expect(wrapper.find('[data-test="pause"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="create"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="detail"]').exists()).toBe(true)
  })

  it('uses row permissions under enforced authorization', async () => {
    vi.mocked(batchJobApi.list).mockResolvedValue(
      page([job({ id: 1, permissions: ['batch.read'] }), job({ id: 2, permissions: ['batch.read', 'batch.manage'] })]),
    )
    const { wrapper } = await mountView({ authorizationEnforced: true, permissions: ['batch.read', 'batch.manage'], tenantPermissions: [] })
    const rows = wrapper.findAll('tbody tr')
    expect(rows[0].find('[data-test="pause"]').exists()).toBe(false)
    expect(rows[1].find('[data-test="pause"]').exists()).toBe(true)
  })

  it('pauses a running job through the api and refreshes', async () => {
    vi.mocked(batchJobApi.pause).mockResolvedValue(job({ state: 'PAUSED', pauseReason: 'MANUAL' }))
    const { wrapper } = await mountView()
    await wrapper.find('[data-test="pause"]').trigger('click')
    await settle()
    expect(batchJobApi.pause).toHaveBeenCalledWith(7)
    expect(vi.mocked(batchJobApi.list).mock.calls.length).toBeGreaterThanOrEqual(2)
  })

  it('cancel asks for confirmation and warns that dispatched devices are not revoked', async () => {
    vi.mocked(batchJobApi.cancel).mockResolvedValue(job({ state: 'CANCELLED' }))
    const { wrapper } = await mountView()
    await wrapper.find('[data-test="cancel"]').trigger('click')
    await settle()
    expect(vi.mocked(ElMessageBox.confirm).mock.calls[0][0]).toContain('已下发的设备不会撤回')
    expect(batchJobApi.cancel).toHaveBeenCalledWith(7)
  })

  it('does not cancel when the confirmation is dismissed', async () => {
    vi.mocked(ElMessageBox.confirm).mockRejectedValueOnce('cancel')
    const { wrapper } = await mountView()
    await wrapper.find('[data-test="cancel"]').trigger('click')
    await settle()
    expect(batchJobApi.cancel).not.toHaveBeenCalled()
  })

  it('filters by state and type', async () => {
    const { wrapper } = await mountView()
    const vm = wrapper.vm as unknown as { filters: { state: string; type: string }; search: () => Promise<void> }
    vm.filters.state = 'PAUSED'
    vm.filters.type = 'INVOKE_SERVICE'
    await vm.search()
    expect(batchJobApi.list).toHaveBeenLastCalledWith(1, 10, { state: 'PAUSED', type: 'INVOKE_SERVICE' })
  })

  it('shows an empty state with a create button when there are no jobs', async () => {
    vi.mocked(batchJobApi.list).mockResolvedValue({ items: [], total: 0, page: 1, size: 10 })
    const { wrapper } = await mountView()
    expect(wrapper.find('.el-empty').exists()).toBe(true)
    expect(wrapper.find('[data-test="empty-create"]').exists()).toBe(true)
  })

  it('renders in English and keeps server-stored job names as they are', async () => {
    setLocale('en', { persist: false })
    vi.mocked(batchJobApi.list).mockResolvedValue(
      page([job({ id: 1, name: '逆变器限值（批量 #3）', state: 'PAUSED', pauseReason: 'THRESHOLD' }), job({ id: 2, state: 'RUNNING' })]),
    )
    const { wrapper } = await mountView()
    const text = wrapper.text()
    for (const s of ['Batch Jobs', 'New batch job', 'Refresh', 'Set desired values', 'Progress', 'Created by', 'Pause', 'Details']) {
      expect(text).toContain(s)
    }
    expect(text).toContain('逆变器限值（批量 #3）')
    expect(wrapper.findAll('[data-test="state-tag"]').map((t) => t.text())).toEqual(['Paused (failure threshold)', 'Running'])
    await wrapper.find('[data-test="cancel"]').trigger('click')
    await settle()
    const [message, title] = vi.mocked(ElMessageBox.confirm).mock.calls[0]
    expect(message).toContain('will not be recalled')
    expect(title).toBe('Cancel job "逆变器限值（批量 #3）"')
  })

})
