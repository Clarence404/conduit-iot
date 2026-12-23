/**
 * RulesRuntimeView 组件测试：布局卡（epoch、S、切换状态）、流表格分页与积压警示、实例表格、
 * 扩容确认文案与错误提示、切换进行中隐藏扩容、设备自检（含 404 / 503）、页面可见时 5 秒轮询且隐藏与卸载后停止。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { AxiosError } from 'axios'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import RulesRuntimeView from './RulesRuntimeView.vue'
import { rulesRuntimeApi } from '@/api/rulesRuntime'
import type { RuntimeLayout, RuntimeStream, RulesRuntimeStatus } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'

vi.mock('@/api/rulesRuntime', () => ({
  rulesRuntimeApi: { status: vi.fn(), scale: vi.fn(), counter: vi.fn() },
}))
vi.mock('@/api/auth', () => ({ authApi: { login: vi.fn(), refresh: vi.fn(), logout: vi.fn(), exitTenant: vi.fn() } }))
vi.mock('@/api/me', () => ({ meApi: { update: vi.fn(), changePassword: vi.fn() } }))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') } }
})

const NOW = 1760400000000

function layout(patch: Partial<RuntimeLayout> = {}): RuntimeLayout {
  return {
    epoch: 3, streams: 4, prevEpoch: null, prevStreams: null, switchedAt: NOW,
    sealedAt: null, prevDeleteAfter: null, lateEpochEntries: 0, ...patch,
  }
}

function stream(index: number, patch: Partial<RuntimeStream> = {}): RuntimeStream {
  return {
    epoch: 3, index, owner: 'inst-a', lagMs: 2000, windowMs: 100000, lagRatio: 0.02,
    checkpointAt: NOW, slots: 10, stateBytes: 2048, ...patch,
  }
}

function status(patch: Partial<RulesRuntimeStatus> = {}): RulesRuntimeStatus {
  return {
    layout: layout(),
    streams: [stream(0), stream(1, { lagMs: 60000, windowMs: 100000, lagRatio: 0.6 })],
    instances: [{ instanceId: 'inst-a', heartbeatAt: NOW, heldStreams: 2 }],
    ...patch,
  }
}

function httpError(statusCode: number, code: string, detail = '服务端文案') {
  return new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
    status: statusCode, data: { code, detail }, statusText: '', headers: {}, config: {} as never,
  } as never)
}

type Vm = { scale(): Promise<void>; lookup(): Promise<void>; deviceKey: string }

const mounted: Array<{ unmount(): void }> = []

async function mountView() {
  const pinia = createTestPinia({ username: 'sysadmin', role: 'PLATFORM_ADMIN', tenantCode: null, tenantName: null })
  const router = createTestRouter()
  await router.push('/rules-runtime')
  await router.isReady()
  const wrapper = mount(RulesRuntimeView, {
    global: { plugins: [pinia, router, ElementPlus] },
    attachTo: document.body,
  })
  mounted.push(wrapper)
  await settle()
  return { wrapper, vm: wrapper.vm as unknown as Vm }
}

describe('RulesRuntimeView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.useFakeTimers()
    vi.mocked(rulesRuntimeApi.status).mockResolvedValue(status())
    vi.mocked(ElMessageBox.confirm).mockResolvedValue('confirm' as never)
  })
  afterEach(() => {
    // 卸载全部组件，避免遗留的可见性监听累计调用次数
    mounted.splice(0).forEach((w) => w.unmount())
    vi.useRealTimers()
  })

  it('shows epoch, stream count and a stable switch state', async () => {
    const { wrapper } = await mountView()
    const card = wrapper.find('[data-test="layout-card"]').text()
    expect(card).toContain('3')
    expect(card).toContain('4')
    expect(card).toContain('无切换')
    expect(wrapper.find('[data-test="scale"]').exists()).toBe(true)
  })

  it('shows a switch in progress and hides the scale button', async () => {
    vi.mocked(rulesRuntimeApi.status).mockResolvedValue(status({ layout: layout({ prevEpoch: 2, prevStreams: 2 }) }))
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="layout-card"]').text()).toContain('进行中')
    expect(wrapper.find('[data-test="scale"]').exists()).toBe(false)
  })

  it('shows sealed time and old-stream delete time', async () => {
    vi.mocked(rulesRuntimeApi.status).mockResolvedValue(
      status({ layout: layout({ prevEpoch: 2, prevStreams: 2, sealedAt: NOW, prevDeleteAfter: NOW + 3600_000 }) }),
    )
    const { wrapper } = await mountView()
    const card = wrapper.find('[data-test="layout-card"]').text()
    expect(card).toContain('已封口')
    expect(card).toContain('旧流最早删除')
    expect(wrapper.find('[data-test="scale"]').exists()).toBe(false)
  })

  it('shows lag as seconds plus percent and flags a ratio of 50 percent or more', async () => {
    const { wrapper } = await mountView()
    const rows = wrapper.findAll('[data-test="stream-table"] tbody tr')
    expect(rows).toHaveLength(2)
    expect(rows[0]!.text()).toContain('2.0 秒（2.0%）')
    expect(rows[0]!.find('.lag-warn').exists()).toBe(false)
    expect(rows[1]!.text()).toContain('60.0 秒（60.0%）')
    expect(rows[1]!.find('.lag-warn').exists()).toBe(true)
  })

  it('shows 20 streams per page', async () => {
    const many = Array.from({ length: 25 }, (_, i) => stream(i))
    vi.mocked(rulesRuntimeApi.status).mockResolvedValue(status({ streams: many }))
    const { wrapper } = await mountView()
    expect(wrapper.findAll('[data-test="stream-table"] tbody tr')).toHaveLength(20)
  })

  it('lists instances', async () => {
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="instance-table"]').text()).toContain('inst-a')
  })

  it('confirms the scale with the doubled count and reloads', async () => {
    vi.mocked(rulesRuntimeApi.scale).mockResolvedValue(layout({ epoch: 4, streams: 8 }))
    const { vm } = await mountView()
    await vm.scale()
    expect(vi.mocked(ElMessageBox.confirm).mock.calls[0]![0]).toBe(
      '实例数上限从 4 变为 8；切换期间规则处理延迟约 30～60 秒，入库不受影响',
    )
    expect(rulesRuntimeApi.scale).toHaveBeenCalledWith(8)
    expect(rulesRuntimeApi.status).toHaveBeenCalledTimes(2)
  })

  it('does not scale when the confirmation is dismissed', async () => {
    vi.mocked(ElMessageBox.confirm).mockRejectedValue('cancel')
    const { vm } = await mountView()
    await vm.scale()
    expect(rulesRuntimeApi.scale).not.toHaveBeenCalled()
  })

  it('shows the counter for a device', async () => {
    vi.mocked(rulesRuntimeApi.counter).mockResolvedValue({
      deviceKey: 'dev1', messages: 7, rawProperties: 30, dedupProperties: 25, maxTs: NOW, connects: 2, disconnects: 1, updatedAt: NOW,
    })
    const { wrapper, vm } = await mountView()
    vm.deviceKey = 'dev1'
    await vm.lookup()
    await settle()
    expect(rulesRuntimeApi.counter).toHaveBeenCalledWith('dev1')
    const t = wrapper.find('[data-test="counter"]').text()
    expect(t).toContain('去重计数')
    expect(t).toContain('25')
    expect(t).toContain('30')
    expect(t).toContain('上下线次数')
    expect(t).toContain('存档时间')
  })

  it('shows no-data on 404 and a runtime hint on 503', async () => {
    vi.mocked(rulesRuntimeApi.counter).mockRejectedValueOnce(httpError(404, 'X'))
    const { wrapper, vm } = await mountView()
    vm.deviceKey = 'dev1'
    await vm.lookup()
    await settle()
    expect(wrapper.find('[data-test="counter-empty"]').text()).toContain('暂无数据')

    vi.mocked(rulesRuntimeApi.counter).mockRejectedValueOnce(httpError(503, 'RUNTIME_DISABLED'))
    await vm.lookup()
    await settle()
    expect(wrapper.find('[data-test="counter-disabled"]').text()).toContain('未运行规则运行时')
  })

  it('polls every 5 seconds while visible, pauses when hidden and stops on unmount', async () => {
    const { wrapper } = await mountView()
    expect(rulesRuntimeApi.status).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(5000)
    expect(rulesRuntimeApi.status).toHaveBeenCalledTimes(2)

    Object.defineProperty(document, 'hidden', { configurable: true, get: () => true })
    document.dispatchEvent(new Event('visibilitychange'))
    await vi.advanceTimersByTimeAsync(20000)
    expect(rulesRuntimeApi.status).toHaveBeenCalledTimes(2)

    Object.defineProperty(document, 'hidden', { configurable: true, get: () => false })
    document.dispatchEvent(new Event('visibilitychange'))
    await settle()
    expect(rulesRuntimeApi.status).toHaveBeenCalledTimes(3)

    wrapper.unmount()
    await vi.advanceTimersByTimeAsync(20000)
    expect(rulesRuntimeApi.status).toHaveBeenCalledTimes(3)
  })

  it('renders in English', async () => {
    setLocale('en', { persist: false })
    const { wrapper } = await mountView()
    expect(wrapper.find('h2').text()).toBe('Rules Runtime')
    expect(wrapper.text()).toContain('Bus layout')
    expect(wrapper.text()).toContain('No switch')
    expect(wrapper.find('[data-test="stream-table"]').text()).toContain('2.0 s (2.0%)')
    expect(wrapper.text()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
    await wrapper.find('[data-test="scale"]').trigger('click')
    await settle()
    expect(ElMessageBox.confirm).toHaveBeenLastCalledWith(
      expect.stringContaining('from 4 to 8'),
      'Scale out',
      expect.objectContaining({ confirmButtonText: 'Scale out', cancelButtonText: 'Cancel' }),
    )
  })

  it('shows the backend detail when scaling is rejected', async () => {
    const err = vi.spyOn(ElMessage, 'error')
    vi.mocked(rulesRuntimeApi.scale).mockRejectedValue(httpError(409, 'RUNTIME_NOT_READY', '流 3 暂无持有者，请稍后再试'))
    const { vm } = await mountView()
    await vm.scale()
    expect(err).toHaveBeenCalledWith('流 3 暂无持有者，请稍后再试')
  })
})
