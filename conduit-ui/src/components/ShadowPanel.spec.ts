/**
 * ShadowPanel 组件测试：四种状态标签与中文原因、只读身份隐藏编辑 / 设置 / 重新下发、保存带 expectedVersion、
 * 409 版本冲突提示并刷新、reported 为 null 时只显示期望值列、产品无可写属性的空状态与引导按钮（需 product.manage）、
 * 拒绝原因落在指定行而其余行提示同批被拒、每 5 秒轮询（假计时器）且卸载后停止；编辑期间轮询刷新后保存仍带打开时的版本（→ 409），
 * 版本更低的迟到轮询响应被丢弃，没有可写且有期望值的行时隐藏「重新下发」。
 */
import { setLocale } from '@/i18n'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import ShadowPanel from './ShadowPanel.vue'
import { shadowApi } from '@/api/shadow'
import type { ShadowRow, ShadowView, UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'

vi.mock('@/api/shadow', () => ({ shadowApi: { get: vi.fn(), patch: vi.fn(), resync: vi.fn() } }))

function row(patch: Partial<ShadowRow> = {}): ShadowRow {
  return {
    id: 'powerLimit',
    name: '有功限值',
    type: 'INT',
    unit: '%',
    min: 0,
    max: 100,
    decimals: null,
    enumItems: [],
    writable: true,
    desired: 80,
    desiredVersion: 7,
    updatedAt: Date.now() - 60_000,
    updatedBy: 'admin',
    reported: 80,
    reportedTs: Date.now() - 5000,
    state: 'SYNCED',
    reason: null,
    ...patch,
  }
}

function shadow(patch: Partial<ShadowView> = {}): ShadowView {
  return {
    version: 7,
    ackedVersion: 6,
    ackedAt: null,
    rejection: null,
    lastSentVersion: 7,
    lastSentAt: new Date(Date.now() - 12_000).toISOString(),
    sendAttempts: 2,
    online: true,
    reportedVisible: true,
    status: 'SYNCED',
    reason: null,
    properties: [row()],
    available: [
      {
        id: 'valve',
        name: '阀门',
        type: 'ENUM',
        unit: null,
        min: null,
        max: null,
        decimals: null,
        enumItems: [
          { value: 0, label: '关闭' },
          { value: 1, label: '开启' },
        ],
      },
    ],
    dispatch: null,
    ...patch,
  }
}

async function mountPanel(user: Partial<UserView> = {}, props: Partial<{ canCommand: boolean }> = {}) {
  const pinia = createTestPinia(user)
  const router = createTestRouter()
  await router.push('/devices/dk1?tab=shadow')
  await router.isReady()
  const push = vi.spyOn(router, 'push')
  const wrapper = mount(ShadowPanel, {
    props: { deviceKey: 'dk1', productKey: 'pk1', canCommand: true, ...props },
    global: { plugins: [pinia, router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, push }
}

function problem(status: number, code: string) {
  const response = { status, statusText: 'err', data: { detail: 'x', code }, headers: {}, config: { headers: new AxiosHeaders() } }
  return new AxiosError('err', 'ERR_BAD_REQUEST', undefined, undefined, response)
}

describe('ShadowPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(shadowApi.get).mockResolvedValue(shadow())
  })
  afterEach(() => {
    vi.useRealTimers()
    document.body.innerHTML = ''
  })

  it('shows a status tag for each of the four statuses and the version line', async () => {
    const cases: [ShadowView['status'], string][] = [
      ['SYNCED', '已同步'],
      ['PENDING', '待同步'],
      ['REJECTED', '设备拒绝'],
      ['EMPTY', '未设置期望值'],
    ]
    for (const [status, label] of cases) {
      vi.mocked(shadowApi.get).mockResolvedValue(shadow({ status, reason: status === 'PENDING' ? 'DEVICE_OFFLINE' : null }))
      const { wrapper } = await mountPanel()
      expect(wrapper.find('[data-test="status-tag"]').text()).toBe(label)
      if (status === 'PENDING') expect(wrapper.find('[data-test="status-reason"]').text()).toBe('设备离线，上线后自动下发')
      wrapper.unmount()
    }
    vi.mocked(shadowApi.get).mockResolvedValue(shadow())
    const { wrapper } = await mountPanel()
    const versions = wrapper.find('[data-test="versions"]').text()
    expect(versions).toContain('期望版本 7')
    expect(versions).toContain('设备已确认 6')
    expect(versions).toContain('第 2 次')
    wrapper.unmount()
  })

  it('shows pending reasons per row in Chinese', async () => {
    vi.mocked(shadowApi.get).mockResolvedValue(
      shadow({ status: 'PENDING', reason: 'VALUE_MISMATCH', properties: [row({ state: 'PENDING', reason: 'VALUE_MISMATCH' })] }),
    )
    const { wrapper } = await mountPanel()
    expect(wrapper.find('[data-test="row-note"]').text()).toBe('上报值与期望不符')
    wrapper.unmount()
  })

  it('hides edit, set and resync for read-only users', async () => {
    const { wrapper } = await mountPanel({}, { canCommand: false })
    expect(wrapper.find('[data-test="open-set"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="resync"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="row-edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="row-clear"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('有功限值')
    wrapper.unmount()
  })

  it('saves with expectedVersion and shows the new version', async () => {
    vi.mocked(shadowApi.patch).mockResolvedValue(shadow({ version: 8, dispatch: 'SENT' }))
    const { wrapper } = await mountPanel()

    await wrapper.find('[data-test="row-edit"]').trigger('click')
    expect(wrapper.find('[data-test="editor"]').exists()).toBe(true)
    wrapper.findComponent({ name: 'ElInputNumber' }).vm.$emit('update:modelValue', 55)
    await settle()
    await wrapper.find('[data-test="save"]').trigger('click')
    await settle()

    expect(shadowApi.patch).toHaveBeenCalledWith('dk1', { powerLimit: 55 }, 7)
    expect(wrapper.find('[data-test="editor"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="versions"]').text()).toContain('期望版本 8')
    wrapper.unmount()
  })

  it('sets a new desired value from the writable properties without one', async () => {
    vi.mocked(shadowApi.patch).mockResolvedValue(shadow({ version: 8, dispatch: 'DEVICE_OFFLINE' }))
    const { wrapper } = await mountPanel()

    await wrapper.find('[data-test="open-set"]').trigger('click')
    const picker = wrapper.find('[data-test="pick-select"]')
    expect(picker.exists()).toBe(true)
    wrapper.findAllComponents({ name: 'ElSelect' })[0].vm.$emit('update:modelValue', 'valve')
    await settle()
    expect(wrapper.find('[data-test="editor"]').text()).toContain('阀门（valve）')
    wrapper.findAllComponents({ name: 'ElSelect' })[0].vm.$emit('update:modelValue', 1)
    await settle()
    await wrapper.find('[data-test="save"]').trigger('click')
    await settle()

    expect(shadowApi.patch).toHaveBeenCalledWith('dk1', { valve: 1 }, 7)
    wrapper.unmount()
  })

  it('clears a desired value by sending null', async () => {
    vi.mocked(shadowApi.patch).mockResolvedValue(shadow({ version: 8, properties: [], dispatch: 'UNCHANGED' }))
    const { wrapper } = await mountPanel()
    await wrapper.find('[data-test="row-clear"]').trigger('click')
    await settle()
    expect(shadowApi.patch).toHaveBeenCalledWith('dk1', { powerLimit: null }, 7)
    wrapper.unmount()
  })

  it('on 409 version conflict warns and reloads the shadow', async () => {
    vi.mocked(shadowApi.patch).mockRejectedValue(problem(409, 'SHADOW_VERSION_CONFLICT'))
    const { wrapper } = await mountPanel()
    vi.mocked(shadowApi.get).mockResolvedValue(shadow({ version: 9 }))

    await wrapper.find('[data-test="row-clear"]').trigger('click')
    await settle()

    expect(shadowApi.get).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="versions"]').text()).toContain('期望版本 9')
    expect(document.body.textContent).toContain('影子已被他人修改')
    wrapper.unmount()
  })

  it('calls resync from the resync button', async () => {
    vi.mocked(shadowApi.resync).mockResolvedValue(shadow({ version: 8, dispatch: 'RETRY_PENDING' }))
    const { wrapper } = await mountPanel()
    await wrapper.find('[data-test="resync"]').trigger('click')
    await settle()
    expect(shadowApi.resync).toHaveBeenCalledWith('dk1')
    expect(wrapper.find('[data-test="versions"]').text()).toContain('期望版本 8')
    wrapper.unmount()
  })

  it('shows only the desired column when reported values are not visible', async () => {
    vi.mocked(shadowApi.get).mockResolvedValue(
      shadow({ reportedVisible: false, status: null, properties: [row({ reported: null, reportedTs: null, state: null })] }),
    )
    const { wrapper } = await mountPanel()
    expect(wrapper.find('[data-test="status-tag"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="reported"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="desired"]').text()).toBe('80 %')
    expect(wrapper.text()).not.toContain('上报值')
    wrapper.unmount()
  })

  it('derives the not-writable tag from writable=false even without state', async () => {
    vi.mocked(shadowApi.get).mockResolvedValue(
      shadow({ reportedVisible: false, status: null, properties: [row({ writable: false, state: null })] }),
    )
    const { wrapper } = await mountPanel()
    expect(wrapper.find('[data-test="row-state"]').text()).toBe('属性已不可写')
    expect(wrapper.find('[data-test="row-edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="row-clear"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('shows an empty state with a guide button only for product managers', async () => {
    vi.mocked(shadowApi.get).mockResolvedValue(shadow({ properties: [], available: [], status: 'EMPTY' }))
    const { wrapper, push } = await mountPanel()
    expect(wrapper.text()).toContain('该产品没有可写属性')
    await wrapper.find('[data-test="goto-model"]').trigger('click')
    expect(push).toHaveBeenCalledWith({
      name: 'product-detail',
      params: { productKey: 'pk1' },
      query: { tab: 'model', model: 'properties' },
    })
    wrapper.unmount()

    const viewer = await mountPanel({ role: 'TENANT_VIEWER' })
    expect(viewer.wrapper.text()).toContain('该产品没有可写属性')
    expect(viewer.wrapper.find('[data-test="goto-model"]').exists()).toBe(false)
    viewer.wrapper.unmount()
  })

  it('puts the rejection reason on the named row and a batch note on the others', async () => {
    vi.mocked(shadowApi.get).mockResolvedValue(
      shadow({
        status: 'REJECTED',
        rejection: { version: 7, code: 3, message: '低于设备最小限值', property: 'powerLimit', at: '2026-12-03T08:00:00Z' },
        properties: [
          row({ state: 'REJECTED' }),
          row({ id: 'valve', name: '阀门', type: 'ENUM', unit: null, enumItems: [{ value: 1, label: '开启' }], desired: 1, state: 'REJECTED' }),
        ],
      }),
    )
    const { wrapper } = await mountPanel()
    const notes = wrapper.findAll('[data-test="row-note"]').map((n) => n.text())
    expect(notes[0]).toContain('低于设备最小限值')
    expect(notes[1]).toBe('同批修改被设备拒绝')
    expect(wrapper.findAll('[data-test="desired"]')[1].text()).toBe('开启（1）')
    wrapper.unmount()
  })

  it('saves with the version seen when the editor opened even if a poll refreshed the view', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    vi.mocked(shadowApi.patch).mockRejectedValue(problem(409, 'SHADOW_VERSION_CONFLICT'))
    const { wrapper } = await mountPanel()

    await wrapper.find('[data-test="row-edit"]').trigger('click')
    wrapper.findComponent({ name: 'ElInputNumber' }).vm.$emit('update:modelValue', 55)
    await settle()
    // 编辑期间他人把版本改到 8，轮询刷新了视图
    vi.mocked(shadowApi.get).mockResolvedValue(shadow({ version: 8 }))
    await vi.advanceTimersByTimeAsync(5000)
    await flushPromises()
    expect(wrapper.find('[data-test="versions"]').text()).toContain('期望版本 8')

    await wrapper.find('[data-test="save"]').trigger('click')
    await flushPromises()

    // 带的是打开编辑区时看到的版本 7，服务端据此返回 409，而不是静默覆盖他人的修改
    expect(shadowApi.patch).toHaveBeenCalledWith('dk1', { powerLimit: 55 }, 7)
    expect(document.body.textContent).toContain('影子已被他人修改')
    expect(wrapper.find('[data-test="editor"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('captures the version when a property is picked for setting', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    vi.mocked(shadowApi.patch).mockResolvedValue(shadow({ version: 9, dispatch: 'SENT' }))
    const { wrapper } = await mountPanel()

    await wrapper.find('[data-test="open-set"]').trigger('click')
    wrapper.findAllComponents({ name: 'ElSelect' })[0].vm.$emit('update:modelValue', 'valve')
    await settle()
    vi.mocked(shadowApi.get).mockResolvedValue(shadow({ version: 8 }))
    await vi.advanceTimersByTimeAsync(5000)
    await flushPromises()
    wrapper.findAllComponents({ name: 'ElSelect' })[0].vm.$emit('update:modelValue', 1)
    await settle()
    await wrapper.find('[data-test="save"]').trigger('click')
    await flushPromises()

    expect(shadowApi.patch).toHaveBeenCalledWith('dk1', { valve: 1 }, 7)
    wrapper.unmount()
  })

  it('ignores a stale poll response with a lower version than the shown one', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    let resolvePoll: (v: ShadowView) => void = () => {}
    const { wrapper } = await mountPanel()
    vi.mocked(shadowApi.patch).mockResolvedValue(shadow({ version: 8, dispatch: 'SENT' }))
    // 轮询请求在保存之前发出、在保存之后才返回旧版本 7
    vi.mocked(shadowApi.get).mockImplementationOnce(() => new Promise((r) => (resolvePoll = r)))
    await vi.advanceTimersByTimeAsync(5000)
    expect(shadowApi.get).toHaveBeenCalledTimes(2)
    await wrapper.find('[data-test="row-clear"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="versions"]').text()).toContain('期望版本 8')

    resolvePoll(shadow({ version: 7 }))
    await flushPromises()

    expect(wrapper.find('[data-test="versions"]').text()).toContain('期望版本 8')
    wrapper.unmount()
  })

  it('hides resync when no row is writable with a desired value', async () => {
    vi.mocked(shadowApi.get).mockResolvedValue(shadow({ properties: [row({ writable: false, state: null })] }))
    const { wrapper } = await mountPanel()
    expect(wrapper.find('[data-test="resync"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="row-clear"]').exists()).toBe(true)
    wrapper.unmount()

    vi.mocked(shadowApi.get).mockResolvedValue(
      shadow({ properties: [row({ writable: false, state: null }), row({ id: 'mode', name: '模式', type: 'TEXT', desired: 'eco' })] }),
    )
    const mixed = await mountPanel()
    expect(mixed.wrapper.find('[data-test="resync"]').exists()).toBe(true)
    mixed.wrapper.unmount()
  })

  it('polls every 5 seconds and stops after unmount', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    const { wrapper } = await mountPanel()
    expect(shadowApi.get).toHaveBeenCalledTimes(1)

    await vi.advanceTimersByTimeAsync(5000)
    await flushPromises()
    expect(shadowApi.get).toHaveBeenCalledTimes(2)
    await vi.advanceTimersByTimeAsync(5000)
    await flushPromises()
    expect(shadowApi.get).toHaveBeenCalledTimes(3)

    wrapper.unmount()
    await vi.advanceTimersByTimeAsync(20_000)
    await flushPromises()
    expect(shadowApi.get).toHaveBeenCalledTimes(3)
  })

  it('renders states, reasons, rejection and editor in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(shadowApi.get).mockResolvedValue(
      shadow({
        status: 'PENDING',
        reason: 'DEVICE_OFFLINE',
        rejection: { version: 7, property: 'powerLimit', code: 3, message: '', at: new Date().toISOString() },
        properties: [row({ name: 'Power limit', state: 'REJECTED' })],
        available: [{ id: 'flag', name: 'Flag', type: 'BOOL', unit: null, min: null, max: null, decimals: null, enumItems: [] }],
      }),
    )
    const { wrapper } = await mountPanel()

    expect(wrapper.find('[data-test="status-tag"]').text()).toBe('Pending sync')
    expect(wrapper.find('[data-test="status-reason"]').text()).toBe('Device is offline; sent when it comes online')
    expect(wrapper.find('[data-test="row-state"]').text()).toBe('Rejected by device')
    expect(wrapper.find('[data-test="row-note"]').text()).toBe('Rejected by device (error code 3)')
    expect(wrapper.find('[data-test="versions"]').text()).toContain('Desired version 7 · Acknowledged 6')
    expect(wrapper.find('[data-test="versions"]').text()).toContain('(attempt 2)')
    expect(wrapper.find('[data-test="rejection"]').text()).toContain('Device rejected version 7: no reason given (error code 3,')
    for (const s of ['Set desired value', 'Resend', 'Desired value', 'Reported value', 'Property', 'Clear']) {
      expect(wrapper.text()).toContain(s)
    }
    await wrapper.find('[data-test="open-set"]').trigger('click')
    wrapper.findAllComponents({ name: 'ElSelect' })[0].vm.$emit('update:modelValue', 'flag')
    await settle()
    const editor = wrapper.find('[data-test="editor"]').text()
    expect(editor).toContain('Flag (flag)')
    expect(editor).toContain('Yes (true)')
    expect(editor).toContain('Cancel')
    wrapper.unmount()
  })

  it('relabels shadow states after the language is switched', async () => {
    const { wrapper } = await mountPanel()
    expect(wrapper.find('[data-test="status-tag"]').text()).toBe('已同步')

    setLocale('en', { persist: false })
    await settle()

    expect(wrapper.find('[data-test="status-tag"]').text()).toBe('Synced')
    expect(wrapper.find('[data-test="row-state"]').text()).toBe('Synced')
    wrapper.unmount()
  })
})
