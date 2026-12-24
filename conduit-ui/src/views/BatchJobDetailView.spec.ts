/**
 * BatchJobDetailView 组件测试：运行中每 3 秒轮询直到终态（假计时器）、灰度 / 阈值暂停的说明与按钮、
 * 取消确认框提示已下发的设备不会撤回、明细按状态筛选与原因中文、「对失败设备新建任务」带 fromJobId 跳转向导、只读隐藏写按钮。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessageBox } from 'element-plus'
import BatchJobDetailView from './BatchJobDetailView.vue'
import { batchJobApi } from '@/api/batchJobs'
import { setLocale } from '@/i18n'
import type { Role } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { counts, item, job } from './batchTestData'

vi.mock('@/api/batchJobs', () => ({
  batchJobApi: { preview: vi.fn(), create: vi.fn(), list: vi.fn(), get: vi.fn(), items: vi.fn(), pause: vi.fn(), resume: vi.fn(), cancel: vi.fn() },
}))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') } }
})

async function mountView(role: Role = 'TENANT_ADMIN') {
  const router = createTestRouter()
  await router.push('/batch-jobs/7')
  await router.isReady()
  const wrapper = mount(BatchJobDetailView, {
    props: { id: '7' },
    global: { plugins: [createTestPinia({ role }), router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, router }
}

describe('BatchJobDetailView', () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    vi.clearAllMocks()
    vi.mocked(batchJobApi.get).mockResolvedValue(job())
    vi.mocked(batchJobApi.items).mockResolvedValue({ items: [item()], total: 1, page: 1, size: 10 })
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  async function tick(ms: number) {
    await vi.advanceTimersByTimeAsync(ms)
    await settle()
  }

  it('polls every 3 seconds while running and stops at a final state', async () => {
    vi.mocked(batchJobApi.get)
      .mockResolvedValueOnce(job({ state: 'RUNNING' }))
      .mockResolvedValueOnce(job({ state: 'RUNNING' }))
      .mockResolvedValue(job({ state: 'COMPLETED', counts: counts({ pending: 0, succeeded: 100 }) }))
    const { wrapper } = await mountView()
    expect(batchJobApi.get).toHaveBeenCalledTimes(1)
    await tick(2900)
    expect(batchJobApi.get).toHaveBeenCalledTimes(1)
    await tick(200)
    expect(batchJobApi.get).toHaveBeenCalledTimes(2)
    await tick(3000)
    expect(batchJobApi.get).toHaveBeenCalledTimes(3)
    expect(wrapper.find('[data-test="state-tag"]').text()).toBe('已完成')
    await tick(10_000)
    expect(batchJobApi.get).toHaveBeenCalledTimes(3)
  })

  it('stops polling after unmount', async () => {
    const { wrapper } = await mountView()
    wrapper.unmount()
    await tick(10_000)
    expect(batchJobApi.get).toHaveBeenCalledTimes(1)
  })

  it('explains a canary pause with the first batch results and a resume button', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(
      job({ state: 'PAUSED', pauseReason: 'CANARY', canarySize: 10, counts: counts({ pending: 90, succeeded: 8, failed: 2 }) }),
    )
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="pause-explain"]').text()).toContain('首批 10 台已完成：成功 8、失败 2，确认后继续剩余 90 台')
    expect(wrapper.find('[data-test="resume"]').exists()).toBe(true)
  })

  it('explains a threshold pause with the failure rate and offers resume and cancel', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(
      job({ state: 'PAUSED', pauseReason: 'THRESHOLD', failureThreshold: 20, counts: counts({ pending: 60, succeeded: 20, failed: 20 }) }),
    )
    const { wrapper } = await mountView()
    const text = wrapper.find('[data-test="pause-explain"]').text()
    expect(text).toContain('失败率 50%')
    expect(text).toContain('阈值 20%')
    expect(wrapper.find('[data-test="resume"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="cancel"]').exists()).toBe(true)
  })

  it('notes first-batch devices that are offline without counting them as done or remaining', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(
      job({ state: 'PAUSED', pauseReason: 'CANARY', canarySize: 10, waitingOnline: 3, counts: counts({ pending: 90, running: 3, succeeded: 5, failed: 2 }) }),
    )
    const { wrapper } = await mountView()
    const text = wrapper.find('[data-test="pause-explain"]').text()
    expect(text).toContain('成功 5、失败 2，确认后继续剩余 90 台')
    expect(text).toContain('首批中 3 台离线，结果待上线后更新')
  })

  it('omits the offline note when no first-batch device is waiting', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(
      job({ state: 'PAUSED', pauseReason: 'CANARY', canarySize: 10, waitingOnline: 0, counts: counts({ pending: 90, succeeded: 8, failed: 2 }) }),
    )
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="pause-explain"]').text()).not.toContain('离线')
  })

  it('explains a threshold pause with the server sample since the last resume, not the cumulative rate', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(
      job({
        state: 'PAUSED',
        pauseReason: 'THRESHOLD',
        failureThreshold: 20,
        counts: counts({ pending: 30, succeeded: 58, failed: 12 }),
        thresholdSample: { finished: 10, failed: 4 },
      }),
    )
    const { wrapper } = await mountView()
    const text = wrapper.find('[data-test="pause-explain"]').text()
    expect(text).toContain('失败率 40%')
    expect(text).toContain('已结束的 10 台')
    expect(text).not.toContain('17.1%')
    expect(wrapper.find('[data-test="stage-rate"]').text()).toBe('40%')
    expect(wrapper.find('[data-test="failure-rate"]').text()).toBe('17.1%')
  })

  it('cancel confirmation says dispatched devices are not revoked', async () => {
    vi.mocked(batchJobApi.cancel).mockResolvedValue(job({ state: 'CANCELLED' }))
    const { wrapper } = await mountView()
    await wrapper.find('[data-test="cancel"]').trigger('click')
    await settle()
    expect(vi.mocked(ElMessageBox.confirm).mock.calls[0][0]).toContain('已下发的设备不会撤回')
    expect(batchJobApi.cancel).toHaveBeenCalledWith(7)
  })

  it('filters the device table by state and shows reasons in Chinese', async () => {
    vi.mocked(batchJobApi.items).mockResolvedValue({
      items: [
        item({ state: 'SKIPPED', reason: 'OFFLINE_UNTIL_DEADLINE', refId: null }),
        item({ seq: 2, deviceKey: 'dk2', state: 'FAILED', reason: 'REJECTED', detail: 'code 3' }),
      ],
      total: 2,
      page: 1,
      size: 10,
    })
    const { wrapper } = await mountView()
    const text = wrapper.find('[data-test="items-table"] tbody').text()
    expect(text).toContain('截止前设备一直离线')
    expect(text).toContain('设备拒绝了期望值（code 3）')
    const vm = wrapper.vm as unknown as { stateFilter: string; search: () => Promise<void> }
    vm.stateFilter = 'FAILED'
    await vm.search()
    expect(batchJobApi.items).toHaveBeenLastCalledWith(7, 1, 10, 'FAILED')
  })

  it('links a device to its shadow tab for desired jobs and control tab for service jobs', async () => {
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="items-table"] tbody a').attributes('href')).toContain('tab=shadow')
    vi.mocked(batchJobApi.get).mockResolvedValue(job({ type: 'INVOKE_SERVICE', payload: { service: 'setValve', params: {} } }))
    const second = await mountView()
    expect(second.wrapper.find('[data-test="items-table"] tbody a').attributes('href')).toContain('tab=control')
  })

  it('shows the target version and upgrade reasons, and links devices to the firmware tab (V0.4-C)', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(
      job({ type: 'UPGRADE_FIRMWARE', payload: { packageId: 2, timeoutMinutes: 60 }, targetVersion: '1.1.0' }),
    )
    vi.mocked(batchJobApi.items).mockResolvedValue({
      items: [
        item({ state: 'FAILED', reason: 'NO_ACK', refId: 'u-1' }),
        item({ seq: 2, deviceKey: 'dk2', state: 'FAILED', reason: 'DEVICE_FAILED', detail: '3 存储空间不足', refId: 'u-2' }),
      ],
      total: 2,
      page: 1,
      size: 10,
    })
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="target-version"]').text()).toBe('1.1.0')
    const text = wrapper.find('[data-test="items-table"] tbody').text()
    expect(text).toContain('设备未在 2 分钟内响应，之后的结果见设备固件记录')
    expect(text).toContain('设备报告失败（3 存储空间不足）')
    expect(wrapper.find('[data-test="items-table"] tbody a').attributes('href')).toContain('tab=firmware')
    expect(wrapper.find('[data-test="items-table"]').text()).toContain('升级 id')
  })

  it('shows that the package was deleted when the job has no target version', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(
      job({ type: 'UPGRADE_FIRMWARE', state: 'PAUSED', pauseReason: 'PACKAGE_DELETED', payload: { packageId: 2, timeoutMinutes: 60 }, targetVersion: null }),
    )
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="target-version"]').text()).toContain('固件包已删除')
    expect(wrapper.text()).toContain('已暂停（固件包已删除）')
    expect(wrapper.text()).toContain('取消后用新包重建')
    // 不能继续：隐藏「继续」，「取消任务」照常
    expect(wrapper.find('[data-test="resume"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="cancel"]').exists()).toBe(true)
  })

  it('creates a follow-up job for failed devices through the wizard query', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(job({ state: 'COMPLETED', counts: counts({ pending: 0, succeeded: 90, failed: 6, unknown: 4 }) }))
    const { wrapper, router } = await mountView()
    await wrapper.find('[data-test="retry-failed"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.name).toBe('batch-job-create')
    expect(router.currentRoute.value.query.fromJobId).toBe('7')
  })

  it('hides the follow-up button when nothing failed', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(job({ state: 'COMPLETED', counts: counts({ pending: 0, succeeded: 100 }) }))
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="retry-failed"]').exists()).toBe(false)
  })

  it('hides all write actions for read-only users', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(
      job({ state: 'PAUSED', pauseReason: 'CANARY', canarySize: 10, counts: counts({ pending: 90, succeeded: 8, failed: 2 }) }),
    )
    const { wrapper } = await mountView('TENANT_VIEWER')
    expect(wrapper.find('[data-test="resume"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="cancel"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="retry-failed"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="pause-explain"]').exists()).toBe(true)
  })

  it('renders the page, pause explanation and item reasons in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(batchJobApi.get).mockResolvedValue(
      job({ type: 'UPGRADE_FIRMWARE', targetVersion: '1.1.0', payload: { packageId: 2, timeoutMinutes: 60 }, state: 'PAUSED', pauseReason: 'CANARY', canarySize: 10, counts: counts({ pending: 90, succeeded: 8, failed: 2 }) }),
    )
    vi.mocked(batchJobApi.items).mockResolvedValue({
      items: [item({ state: 'SKIPPED', reason: 'OFFLINE_UNTIL_DEADLINE' }), item({ seq: 2, state: 'FAILED', reason: 'NO_ACK' })],
      total: 2, page: 1, size: 10,
    })
    const { wrapper } = await mountView()
    const text = wrapper.text()
    for (const s of ['Upgrade firmware', 'Progress', 'Job information', 'Target version', 'Devices', 'Offline until the deadline',
      'The device did not respond to the upgrade', 'Upgrade to 1.1.0 (per-device validity: 60 min)', 'Project: 华东示范项目', 'Resume', 'Cancel job']) {
      expect(text).toContain(s)
    }
    expect(wrapper.find('[data-test="pause-explain"]').text()).toContain('First batch of 10 finished: 8 succeeded, 2 failed')
    expect(wrapper.find('[data-test="state-tag"]').text()).toBe('Paused (canary)')
  })


  it('uses the singular in English and words platform-admin creation by the tenant being operated', async () => {
    setLocale('en', { persist: false })
    vi.mocked(batchJobApi.get).mockResolvedValue(job({ canarySize: 1, rate: 1, impersonated: true }))
    const { wrapper } = await mountView()
    const text = wrapper.text()
    expect(text).toContain('1 device/s (up to 100 in flight)')
    expect(text).toMatch(/First batch \(canary\)\s*1 device(?!s)/)
    expect(text).toContain('(platform admin operating this tenant)')
  })

})
