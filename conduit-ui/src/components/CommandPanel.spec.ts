/**
 * CommandPanel 组件测试：无下发权限时不渲染发送区、离线禁用发送并提示（含接口返回 DEVICE_OFFLINE）、按参数类型生成控件、
 * 发送后插入列表顶部并每秒轮询到终态即停、超过有效期 + 35 秒（覆盖清扫的 30 秒宽限期）也停、卸载与切换设备后不再请求（假计时器）、
 * 产品没有服务时显示跳到物模型「服务」标签的引导按钮；下发未返回时卸载不再插行与轮询；接口离线提示 10 秒后解除；
 * 浮点参数按小数位取步长与精度。
 */
import { setLocale } from '@/i18n'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus, { ElInputNumber } from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import CommandPanel from './CommandPanel.vue'
import { commandApi } from '@/api/commands'
import { serviceApi } from '@/api/services'
import type { CommandView, ServiceView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'

vi.mock('@/api/commands', () => ({ commandApi: { issue: vi.fn(), list: vi.fn(), get: vi.fn() } }))
vi.mock('@/api/services', () => ({
  serviceApi: { list: vi.fn(), create: vi.fn(), update: vi.fn(), remove: vi.fn() },
}))

const valve: ServiceView = {
  identifier: 'setValve',
  name: '阀门控制',
  description: null,
  timeoutSeconds: 10,
  createdAt: '2026-11-25T00:00:00Z',
  updatedAt: '2026-11-25T00:00:00Z',
  inputParams: [
    { identifier: 'open', name: '开阀', dataType: 'BOOL', required: true, min: null, max: null, decimals: null, enumItems: null, unit: null },
    {
      identifier: 'mode',
      name: '模式',
      dataType: 'ENUM',
      required: false,
      min: null,
      max: null,
      decimals: null,
      enumItems: [
        { value: 0, label: '自动' },
        { value: 1, label: '手动' },
      ],
      unit: null,
    },
    { identifier: 'percent', name: '开度', dataType: 'INT', required: false, min: 0, max: 100, decimals: null, enumItems: null, unit: '%' },
    { identifier: 'note', name: '备注', dataType: 'TEXT', required: false, min: null, max: null, decimals: null, enumItems: null, unit: null },
  ],
}

function command(patch: Partial<CommandView> = {}): CommandView {
  return {
    id: 'c-new',
    service: 'setValve',
    serviceName: '阀门控制',
    params: { open: true },
    status: 'PENDING',
    failureReason: null,
    createdByName: 'admin',
    impersonated: false,
    createdAt: '2026-11-25T08:00:00Z',
    sentAt: null,
    finishedAt: null,
    expiresAt: '2026-11-25T08:00:10Z',
    replyCode: null,
    replyMessage: null,
    replyData: null,
    lateReply: false,
    ...patch,
  }
}

const old = command({ id: 'c-old', status: 'SUCCEEDED', replyCode: 0, finishedAt: '2026-11-25T08:00:01Z' })

type Vm = {
  selected: string
  values: Record<string, unknown>
  send(): Promise<void>
}

async function mountPanel(props: Partial<{ deviceKey: string; online: boolean; canCommand: boolean }> = {}) {
  const pinia = createTestPinia()
  const router = createTestRouter()
  await router.push('/devices/dk1?tab=control')
  await router.isReady()
  const push = vi.spyOn(router, 'push')
  const wrapper = mount(CommandPanel, {
    props: { deviceKey: 'dk1', productKey: 'pk1', online: true, canCommand: true, ...props },
    global: { plugins: [pinia, router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, vm: wrapper.vm as unknown as Vm, push }
}

function conflict(code: string) {
  const response = {
    status: 409,
    statusText: 'Conflict',
    data: { detail: '设备不在线，不能下发指令', code },
    headers: {},
    config: { headers: new AxiosHeaders() },
  }
  return new AxiosError('conflict', 'ERR_BAD_REQUEST', undefined, undefined, response)
}

describe('CommandPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(serviceApi.list).mockResolvedValue([valve])
    vi.mocked(commandApi.list).mockResolvedValue({ items: [old], total: 1, page: 1, size: 10 })
  })
  afterEach(() => {
    vi.useRealTimers()
    document.body.innerHTML = ''
  })

  it('hides the send area without device.command but still lists the records', async () => {
    const { wrapper } = await mountPanel({ canCommand: false })

    expect(wrapper.find('[data-test="command-send"]').exists()).toBe(false)
    expect(commandApi.list).toHaveBeenCalledWith('dk1', 1, 10, undefined)
    expect(wrapper.text()).toContain('阀门控制')
    expect(wrapper.text()).toContain('成功')
    wrapper.unmount()
  })

  it('builds a control for each parameter type', async () => {
    const { wrapper } = await mountPanel()

    const send = wrapper.find('[data-test="command-send"]')
    expect(send.exists()).toBe(true)
    expect(send.find('[data-test="param-open"] .el-radio-group').exists()).toBe(true)
    expect(send.find('[data-test="param-mode"] .el-select').exists()).toBe(true)
    const percent = send.find('[data-test="param-percent"]')
    expect(percent.find('.el-input-number').exists()).toBe(true)
    expect(percent.text()).toContain('%')
    expect(percent.text()).toContain('0 ~ 100')
    expect(send.find('[data-test="param-note"] .el-input').exists()).toBe(true)
    wrapper.unmount()
  })

  it('disables sending for an offline device and says why', async () => {
    const { wrapper } = await mountPanel({ online: false })

    const button = wrapper.find('[data-test="command-submit"]')
    expect(button.attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('设备离线，无法下发')
    wrapper.unmount()
  })

  it('shows the offline hint when the server answers DEVICE_OFFLINE', async () => {
    vi.mocked(commandApi.issue).mockRejectedValue(conflict('DEVICE_OFFLINE'))
    const { wrapper, vm } = await mountPanel()
    expect(wrapper.text()).not.toContain('设备离线，无法下发')

    vm.values.open = true
    await vm.send()
    await settle()

    expect(wrapper.text()).toContain('设备离线，无法下发')
    wrapper.unmount()
  })

  it('sends only the filled params, inserts the record on top and polls it every second until a terminal status', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    vi.mocked(commandApi.issue).mockResolvedValue(command())
    vi.mocked(commandApi.get)
      .mockResolvedValueOnce(command({ status: 'SENT', sentAt: '2026-11-25T08:00:00.1Z' }))
      .mockResolvedValueOnce(command({ status: 'SUCCEEDED', replyCode: 0, finishedAt: '2026-11-25T08:00:01Z' }))
    const { wrapper, vm } = await mountPanel()

    vm.values.open = false
    vm.values.percent = 40
    await vm.send()
    await flushPromises()

    expect(commandApi.issue).toHaveBeenCalledWith('dk1', 'setValve', { open: false, percent: 40 })
    let rows = wrapper.findAll('.el-table__body tbody tr')
    expect(rows[0].text()).toContain('待发送')
    expect(rows[1].text()).toContain('成功')

    await vi.advanceTimersByTimeAsync(1000)
    await flushPromises()
    expect(commandApi.get).toHaveBeenCalledTimes(1)
    expect(commandApi.get).toHaveBeenCalledWith('dk1', 'c-new')
    rows = wrapper.findAll('.el-table__body tbody tr')
    expect(rows[0].text()).toContain('已发送')

    await vi.advanceTimersByTimeAsync(1000)
    await flushPromises()
    expect(commandApi.get).toHaveBeenCalledTimes(2)
    rows = wrapper.findAll('.el-table__body tbody tr')
    expect(rows[0].text()).toContain('成功')

    await vi.advanceTimersByTimeAsync(5000)
    await flushPromises()
    expect(commandApi.get).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('keeps polling through the sweeper grace and stops after the service timeout plus 35 seconds', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    vi.mocked(commandApi.issue).mockResolvedValue(command())
    vi.mocked(commandApi.get).mockResolvedValue(command({ status: 'PENDING' }))
    const { wrapper, vm } = await mountPanel()

    vm.values.open = true
    await vm.send()
    await flushPromises()
    // 服务超时 10 秒：PENDING 要再等清扫的 30 秒宽限期才会变为结果未知，40 秒时仍在轮询
    for (let i = 0; i < 40; i++) {
      await vi.advanceTimersByTimeAsync(1000)
    }
    expect(vi.mocked(commandApi.get).mock.calls.length).toBeGreaterThanOrEqual(39)
    for (let i = 0; i < 20; i++) {
      await vi.advanceTimersByTimeAsync(1000)
    }
    const calls = vi.mocked(commandApi.get).mock.calls.length
    expect(calls).toBeGreaterThanOrEqual(44)
    expect(calls).toBeLessThanOrEqual(45)
    wrapper.unmount()
  })

  it('makes no more requests after unmount', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    vi.mocked(commandApi.issue).mockResolvedValue(command())
    vi.mocked(commandApi.get).mockResolvedValue(command({ status: 'SENT' }))
    const { wrapper, vm } = await mountPanel()

    vm.values.open = true
    await vm.send()
    await flushPromises()
    await vi.advanceTimersByTimeAsync(1000)
    expect(commandApi.get).toHaveBeenCalledTimes(1)

    wrapper.unmount()
    await vi.advanceTimersByTimeAsync(10000)
    expect(commandApi.get).toHaveBeenCalledTimes(1)
  })

  it('stops polling the old device when the deviceKey changes', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    vi.mocked(commandApi.issue).mockResolvedValue(command())
    vi.mocked(commandApi.get).mockResolvedValue(command({ status: 'SENT' }))
    const { wrapper, vm } = await mountPanel()

    vm.values.open = true
    await vm.send()
    await flushPromises()
    await wrapper.setProps({ deviceKey: 'dk2' })
    await flushPromises()
    await vi.advanceTimersByTimeAsync(5000)

    expect(commandApi.get).not.toHaveBeenCalled()
    expect(commandApi.list).toHaveBeenLastCalledWith('dk2', 1, 10, undefined)
    wrapper.unmount()
  })

  it('guides to the product services tab when the product defines no service', async () => {
    vi.mocked(serviceApi.list).mockResolvedValue([])
    const { wrapper, push } = await mountPanel()

    expect(wrapper.find('[data-test="command-submit"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('该产品尚未定义服务')
    await wrapper.find('[data-test="goto-services"]').trigger('click')

    expect(push).toHaveBeenCalledWith({
      name: 'product-detail',
      params: { productKey: 'pk1' },
      query: { tab: 'model', model: 'services' },
    })
    wrapper.unmount()
  })

  it('neither inserts nor polls when the panel unmounts while the issue is pending', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    let resolveIssue: (c: CommandView) => void = () => {}
    vi.mocked(commandApi.issue).mockReturnValue(new Promise<CommandView>((r) => (resolveIssue = r)))
    vi.mocked(commandApi.get).mockResolvedValue(command({ status: 'SENT' }))
    const { wrapper, vm } = await mountPanel()

    vm.values.open = true
    const sending = vm.send()
    wrapper.unmount()
    resolveIssue(command())
    await sending
    await flushPromises()
    await vi.advanceTimersByTimeAsync(10000)

    expect(commandApi.get).not.toHaveBeenCalled()
  })

  it('does not poll when the panel unmounts while reloading page 1 after a send from another page', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    vi.mocked(commandApi.issue).mockResolvedValue(command())
    vi.mocked(commandApi.get).mockResolvedValue(command({ status: 'SENT' }))
    const { wrapper, vm } = await mountPanel()
    ;(wrapper.vm as unknown as { statusFilter: string }).statusFilter = 'FAILED'
    let resolveList: (v: { items: CommandView[]; total: number; page: number; size: number }) => void = () => {}
    vi.mocked(commandApi.list).mockReturnValue(new Promise((r) => (resolveList = r)))

    vm.values.open = true
    const sending = vm.send()
    await flushPromises()
    wrapper.unmount()
    resolveList({ items: [command()], total: 1, page: 1, size: 10 })
    await sending
    await vi.advanceTimersByTimeAsync(10000)

    expect(commandApi.get).not.toHaveBeenCalled()
  })

  it('clears the DEVICE_OFFLINE hint after 10 seconds so sending is possible again', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    vi.mocked(commandApi.issue).mockRejectedValueOnce(conflict('DEVICE_OFFLINE'))
    const { wrapper, vm } = await mountPanel()

    vm.values.open = true
    await vm.send()
    await flushPromises()
    const button = () => wrapper.find('[data-test="command-submit"]')
    expect(wrapper.text()).toContain('设备离线，无法下发')
    expect(button().attributes('disabled')).toBeDefined()

    await vi.advanceTimersByTimeAsync(9000)
    await flushPromises()
    expect(wrapper.text()).toContain('设备离线，无法下发')

    await vi.advanceTimersByTimeAsync(1000)
    await flushPromises()
    expect(wrapper.text()).not.toContain('设备离线，无法下发')
    expect(button().attributes('disabled')).toBeUndefined()

    vi.mocked(commandApi.issue).mockResolvedValueOnce(command({ status: 'SUCCEEDED' }))
    await vm.send()
    expect(commandApi.issue).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('derives the DOUBLE step and precision from decimals', async () => {
    const param = (identifier: string, decimals: number | null) => ({
      identifier,
      name: identifier,
      dataType: 'DOUBLE' as const,
      required: false,
      min: null,
      max: null,
      decimals,
      enumItems: null,
      unit: null,
    })
    vi.mocked(serviceApi.list).mockResolvedValue([
      { ...valve, inputParams: [param('d0', 0), param('d2', 2), param('dn', null), valve.inputParams[2]] },
    ])
    const { wrapper } = await mountPanel()

    const input = (id: string) => wrapper.find(`[data-test="param-${id}"]`).findComponent(ElInputNumber)
    expect(input('d0').props()).toMatchObject({ step: 1, precision: 0 })
    expect(input('d2').props()).toMatchObject({ step: 0.01, precision: 2 })
    expect(input('dn').props('step')).toBe(0.1)
    expect(input('dn').props('precision')).toBeUndefined()
    expect(input('percent').props()).toMatchObject({ step: 1, precision: 0 })
    wrapper.unmount()
  })

  it('renders in English, including command states', async () => {
    setLocale('en', { persist: false })
    vi.mocked(commandApi.list).mockResolvedValue({
      items: [
        command({ id: 'c-1', status: 'TIMED_OUT', failureReason: 'NO_DISPATCH_REPORT', serviceName: 'Valve' }),
        command({ id: 'c-2', status: 'NOT_SENT', failureReason: 'NO_SUBSCRIBER', serviceName: null, impersonated: true }),
      ],
      total: 2,
      page: 1,
      size: 10,
    })
    const { wrapper } = await mountPanel({ online: false })

    const text = wrapper.text()
    for (const s of ['Service', 'Command history', 'Send', 'Device is offline; commands cannot be sent', 'Timeout 10 s',
      'Result unknown', 'Not sent: Device not subscribed to commands', 'No send report received', '(service deleted)', 'admin (via platform)']) {
      expect(text).toContain(s)
    }
    expect(wrapper.find('[data-test="param-open"]').text()).toContain('Yes (true)')
    wrapper.unmount()
  })

  it('relabels command states after the language is switched', async () => {
    const { wrapper } = await mountPanel({ canCommand: false })
    expect(wrapper.text()).toContain('成功')

    setLocale('en', { persist: false })
    await settle()

    expect(wrapper.text()).toContain('Succeeded')
    expect(wrapper.text()).not.toContain('成功')
    wrapper.unmount()
  })
})
