/**
 * CredentialPanel 组件测试（V0.4-B spec 7「凭据」标签）：七种轮换状态中文、离线时「在线轮换」禁用并提示、
 * 有进行中的轮换时每 5 秒刷新（假计时器）并在结束后停止、只读身份不显示任何操作、
 * 「在线轮换」与「重置密钥」确认框文案（含在线轮换不能用于已泄露的密钥、怀疑泄露用重置）、取消轮换、
 * 发起时接口返回 409 DEVICE_OFFLINE 显示离线提示并在 10 秒后解除。
 */
import { setLocale } from '@/i18n'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import CredentialPanel from './CredentialPanel.vue'
import { credentialApi } from '@/api/credentials'
import { deviceApi } from '@/api/devices'
import type { DeviceView, RotationState, RotationView } from '@/api/types'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/credentials', () => ({ credentialApi: { issue: vi.fn(), list: vi.fn(), cancel: vi.fn() } }))
vi.mock('@/api/devices', () => ({ deviceApi: { get: vi.fn(), resetSecret: vi.fn() } }))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') },
    ElMessage: { ...actual.ElMessage, success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

function apiError(status: number, data: Record<string, unknown>) {
  return new AxiosError('x', 'ERR', undefined, undefined, {
    status,
    data,
    statusText: '',
    headers: {},
    config: { headers: new AxiosHeaders() },
  })
}

function device(patch: Partial<DeviceView> = {}): DeviceView {
  return {
    deviceKey: 'dk1',
    name: '1号逆变器',
    productKey: 'pk1',
    status: 'ENABLED',
    online: true,
    lastReportAt: null,
    createdAt: '2026-12-01T00:00:00Z',
    secretUpdatedAt: '2026-12-02T08:00:00Z',
    activeRotation: null,
    ...patch,
  }
}

function rotation(state: RotationState, patch: Partial<RotationView> = {}): RotationView {
  return {
    id: `r-${state}`,
    state,
    reason: null,
    deviceCode: null,
    deviceMessage: null,
    createdByName: 'admin',
    batchJobId: null,
    createdAt: '2026-12-04T00:00:00Z',
    ackedAt: null,
    completedAt: null,
    expiresAt: '2026-12-05T00:00:00Z',
    ...patch,
  }
}

function page(items: RotationView[]) {
  return { items, total: items.length, page: 1, size: 10 }
}

async function mountPanel(d: DeviceView = device(), canRotate = true) {
  const wrapper = mount(CredentialPanel, {
    props: { device: d, canRotate },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return wrapper
}

function button(wrapper: ReturnType<typeof mount>, label: string) {
  return wrapper.findAll('button').find((b) => b.text() === label)
}

describe('CredentialPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(credentialApi.list).mockResolvedValue(page([]))
    vi.mocked(deviceApi.get).mockResolvedValue(device())
  })
  afterEach(() => {
    vi.useRealTimers()
    document.body.innerHTML = ''
  })

  it('shows all seven rotation states in Chinese with reason and device reply', async () => {
    vi.mocked(credentialApi.list).mockResolvedValue(
      page([
        rotation('PENDING'),
        rotation('ACKED'),
        rotation('COMPLETED'),
        rotation('REJECTED', { deviceCode: 1, deviceMessage: '设备不支持在线轮换' }),
        rotation('EXPIRED', { reason: 'NO_ACK' }),
        rotation('CANCELLED', { reason: 'RESET' }),
        rotation('SUPERSEDED'),
      ]),
    )
    const wrapper = await mountPanel()
    const text = wrapper.find('[data-test="rotation-table"]').text()
    expect(wrapper.find('[data-test="secret-updated"]').text()).toContain('2026')
    for (const label of ['等待确认', '已保存待重连', '已完成', '设备拒绝', '已过期', '已取消', '已被取代']) {
      expect(text).toContain(label)
    }
    expect(text).toContain('设备未确认')
    expect(text).toContain('已重置密钥')
    expect(text).toContain('1 设备不支持在线轮换')
    expect(credentialApi.list).toHaveBeenCalledWith('dk1', 1, 10)
    wrapper.unmount()
  })

  it('disables 在线轮换 with a hint when the device is offline', async () => {
    const wrapper = await mountPanel(device({ online: false }))
    expect(button(wrapper, '在线轮换')!.attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('设备离线，无法在线轮换')
    // 重置密钥不依赖在线
    expect(button(wrapper, '重置密钥')!.attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('shows the offline message and disables 在线轮换 when issuing returns 409 DEVICE_OFFLINE', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    vi.mocked(credentialApi.issue).mockRejectedValue(apiError(409, { code: 'DEVICE_OFFLINE', detail: '设备不在线，无法在线轮换' }))
    const wrapper = await mountPanel()
    await button(wrapper, '在线轮换')!.trigger('click')
    await vi.advanceTimersByTimeAsync(0)

    expect(credentialApi.issue).toHaveBeenCalledWith('dk1')
    expect(ElMessage.error).toHaveBeenCalledWith('设备不在线，无法在线轮换')
    expect(button(wrapper, '在线轮换')!.attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('设备离线，无法在线轮换')
    expect(wrapper.find('[data-test="active-rotation"]').text()).toContain('无')

    // 页面上的在线状态不轮询：10 秒后解除离线提示，允许再试
    await vi.advanceTimersByTimeAsync(10_000)
    expect(button(wrapper, '在线轮换')!.attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('hides every action from a read-only identity', async () => {
    const active = { id: 'r-1', state: 'PENDING' as const, expiresAt: '2026-12-05T00:00:00Z' }
    const wrapper = await mountPanel(device({ activeRotation: active }), false)
    expect(button(wrapper, '在线轮换')).toBeUndefined()
    expect(button(wrapper, '取消轮换')).toBeUndefined()
    expect(button(wrapper, '重置密钥')).toBeUndefined()
    // 仍可查看状态与记录
    expect(wrapper.text()).toContain('等待确认')
    wrapper.unmount()
  })

  it('refreshes every 5 seconds while a rotation is in progress and stops after it ends', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    const active = { id: 'r-1', state: 'PENDING' as const, expiresAt: '2026-12-05T00:00:00Z' }
    vi.mocked(deviceApi.get).mockResolvedValue(device({ activeRotation: { ...active, state: 'ACKED' } }))
    const wrapper = await mountPanel(device({ activeRotation: active }))
    expect(credentialApi.list).toHaveBeenCalledTimes(1)

    await vi.advanceTimersByTimeAsync(5000)
    expect(deviceApi.get).toHaveBeenCalledTimes(1)
    expect(credentialApi.list).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="active-rotation"]').text()).toContain('已保存待重连')
    expect(wrapper.emitted('updated')).toHaveLength(1)

    // 轮换完成：设备视图不再有进行中的轮换，之后不再刷新
    vi.mocked(deviceApi.get).mockResolvedValue(device({ activeRotation: null, secretUpdatedAt: '2026-12-04T00:00:02Z' }))
    await vi.advanceTimersByTimeAsync(5000)
    expect(deviceApi.get).toHaveBeenCalledTimes(2)
    await vi.advanceTimersByTimeAsync(20000)
    expect(deviceApi.get).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="active-rotation"]').text()).toContain('无')
    wrapper.unmount()
  })

  it('confirms 在线轮换 with the protocol note and the leaked-secret warning, then starts polling', async () => {
    vi.mocked(credentialApi.issue).mockResolvedValue(rotation('PENDING', { id: 'r-new' }))
    const wrapper = await mountPanel()
    await button(wrapper, '在线轮换')!.trigger('click')
    await settle()

    const message = vi.mocked(ElMessageBox.confirm).mock.calls[0]![0] as string
    expect(message).toContain('新旧密钥并存，设备用新密钥连上后旧密钥失效')
    expect(message).toContain('设备需支持在线轮换协议')
    expect(message).toContain('不能用于已泄露的密钥')
    expect(credentialApi.issue).toHaveBeenCalledWith('dk1')
    expect(wrapper.find('[data-test="active-rotation"]').text()).toContain('等待确认')
    wrapper.unmount()
  })

  it('confirms 重置密钥 with the offline-delivery note and shows the new secret once', async () => {
    vi.mocked(deviceApi.resetSecret).mockResolvedValue({ deviceKey: 'dk1', deviceSecret: 'x'.repeat(32) })
    const wrapper = await mountPanel()
    await button(wrapper, '重置密钥')!.trigger('click')
    await settle()

    const message = vi.mocked(ElMessageBox.confirm).mock.calls[0]![0] as string
    expect(message).toContain('旧密钥立即失效，新密钥须线下写入设备')
    expect(message).toContain('怀疑密钥泄露时应使用此方式')
    expect(deviceApi.resetSecret).toHaveBeenCalledWith('dk1')
    expect(document.body.textContent).toContain('x'.repeat(32))
    wrapper.unmount()
  })

  it('cancels the rotation in progress', async () => {
    const active = { id: 'r-1', state: 'ACKED' as const, expiresAt: '2026-12-05T00:00:00Z' }
    vi.mocked(credentialApi.cancel).mockResolvedValue(rotation('CANCELLED', { id: 'r-1' }))
    vi.mocked(deviceApi.get).mockResolvedValue(device())
    const wrapper = await mountPanel(device({ activeRotation: active }))
    await button(wrapper, '取消轮换')!.trigger('click')
    await settle()

    expect(credentialApi.cancel).toHaveBeenCalledWith('dk1', 'r-1')
    expect(button(wrapper, '取消轮换')).toBeUndefined()
    wrapper.unmount()
  })

  it('shows Chinese text for 409 SUB_DEVICE_VIA_GATEWAY when issuing (V0.4-D)', async () => {
    vi.mocked(credentialApi.issue).mockRejectedValue(apiError(409, { code: 'SUB_DEVICE_VIA_GATEWAY', detail: 'x' }))
    const wrapper = await mountPanel()
    await button(wrapper, '在线轮换')!.trigger('click')
    await settle()

    expect(ElMessage.error).toHaveBeenCalledWith(expect.stringContaining('经网关接入'))
    wrapper.unmount()
  })

  it('renders in English with states, reasons and both confirm prompts', async () => {
    setLocale('en', { persist: false })
    vi.mocked(credentialApi.list).mockResolvedValue(page([rotation('EXPIRED', { reason: 'NO_ACK' }), rotation('SUPERSEDED')]))
    vi.mocked(ElMessageBox.confirm).mockRejectedValue('cancel')
    const wrapper = await mountPanel()

    for (const s of ['Current secret effective since', 'Rotation in progress: ', 'None', 'Expired', 'Superseded', 'Device did not acknowledge', 'Started by', 'Device reply']) {
      expect(wrapper.text()).toContain(s)
    }
    await button(wrapper, 'Rotate online')!.trigger('click')
    await settle()
    await button(wrapper, 'Reset secret')!.trigger('click')
    await settle()

    const calls = vi.mocked(ElMessageBox.confirm).mock.calls
    expect(calls[0][0]).toContain('cannot be used for a leaked secret')
    expect(calls[0][1]).toBe('Rotate secret online')
    expect(calls[0][2]).toMatchObject({ confirmButtonText: 'Start rotation', cancelButtonText: 'Cancel' })
    expect(calls[1][0]).toContain('old secret becomes invalid immediately')
    expect(calls[1][1]).toBe('Reset secret')
    expect(calls[1][2]).toMatchObject({ confirmButtonText: 'Reset', cancelButtonText: 'Cancel' })
    wrapper.unmount()
  })
})
