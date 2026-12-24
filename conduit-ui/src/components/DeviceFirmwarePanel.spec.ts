/**
 * DeviceFirmwarePanel 组件测试（V0.4-C spec 7 设备「固件」标签）：当前版本与未上报的「—」、进行中升级的步骤与进度条、
 * 有进行中的升级时每 3 秒刷新（假计时器）并在结束后停止、与当前版本相同的包不可选并注明「已是此版本」、发起升级的请求体、
 * 离线时「升级固件」禁用并提示、「取消升级」确认框写明不撤回设备上已开始的安装、退役设备与只读身份不显示操作、
 * 失败记录显示设备回执、发起时接口错误码显示中文。
 */
import { setLocale } from '@/i18n'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import DeviceFirmwarePanel from './DeviceFirmwarePanel.vue'
import { firmwareApi, otaUpgradeApi } from '@/api/ota'
import { deviceApi } from '@/api/devices'
import type { ActiveUpgradeView, DeviceView, FirmwarePackageView, UpgradeState, UpgradeView } from '@/api/types'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/ota', () => ({
  firmwareApi: { list: vi.fn(), upload: vi.fn(), remove: vi.fn() },
  otaUpgradeApi: { issue: vi.fn(), list: vi.fn(), cancel: vi.fn() },
}))
vi.mock('@/api/devices', () => ({ deviceApi: { get: vi.fn() } }))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') },
    ElMessage: { ...actual.ElMessage, success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

function apiError(status: number, code: string, detail: string) {
  return new AxiosError('x', 'ERR', undefined, undefined, {
    status,
    data: { code, detail },
    statusText: '',
    headers: {},
    config: { headers: new AxiosHeaders() },
  })
}

function device(patch: Partial<DeviceView> = {}): DeviceView {
  return {
    deviceKey: 'dk1',
    name: '1号水表',
    productKey: 'pk1',
    status: 'ENABLED',
    online: true,
    lastReportAt: null,
    createdAt: '2026-12-01T00:00:00Z',
    firmwareVersion: '1.0.0',
    firmwareChangedAt: '2026-12-04T07:00:00Z',
    activeUpgrade: null,
    ...patch,
  }
}

function active(patch: Partial<ActiveUpgradeView> = {}): ActiveUpgradeView {
  return { id: 'u-1', targetVersion: '1.1.0', state: 'IN_PROGRESS', step: 'DOWNLOADING', percent: 50, expiresAt: '2099-01-01T00:00:00Z', ...patch }
}

function upgrade(state: UpgradeState, patch: Partial<UpgradeView> = {}): UpgradeView {
  return {
    id: `u-${state}`,
    fromVersion: '1.0.0',
    targetVersion: '1.1.0',
    packageId: 2,
    state,
    step: null,
    percent: null,
    reason: null,
    deviceCode: null,
    deviceMessage: null,
    lateResult: false,
    createdByName: 'admin',
    batchJobId: null,
    createdAt: '2026-12-04T08:00:00Z',
    progressAt: null,
    finishedAt: null,
    expiresAt: '2026-12-04T09:00:00Z',
    ...patch,
  }
}

function pkg(id: number, version: string): FirmwarePackageView {
  return {
    id,
    version,
    fileName: `meter-${version}.bin`,
    size: 262144,
    sha256: 'a'.repeat(64),
    sign: null,
    signAlg: null,
    description: null,
    createdByName: 'admin',
    createdAt: '2026-12-04T08:00:00Z',
  }
}

function page<T>(items: T[]) {
  return { items, total: items.length, page: 1, size: 10 }
}

async function mountPanel(d: DeviceView = device(), canCommand = true) {
  const wrapper = mount(DeviceFirmwarePanel, {
    props: { device: d, canCommand },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return wrapper
}

function button(wrapper: ReturnType<typeof mount>, label: string) {
  return wrapper.findAll('button').find((b) => b.text() === label)
}

describe('DeviceFirmwarePanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(otaUpgradeApi.list).mockResolvedValue(page([]))
    vi.mocked(firmwareApi.list).mockResolvedValue(page([pkg(2, '1.1.0'), pkg(1, '1.0.0')]))
    vi.mocked(deviceApi.get).mockResolvedValue(device())
  })
  afterEach(() => {
    vi.useRealTimers()
    document.body.innerHTML = ''
  })

  it('shows the current version, or — when the device never reported one', async () => {
    const wrapper = await mountPanel()
    expect(wrapper.find('[data-test="firmware-version"]').text()).toBe('1.0.0')
    expect(otaUpgradeApi.list).toHaveBeenCalledWith('dk1', 1, 10)
    wrapper.unmount()

    const none = await mountPanel(device({ firmwareVersion: null, firmwareChangedAt: null }))
    expect(none.find('[data-test="firmware-version"]').text()).toBe('—')
    expect(none.find('[data-test="active-upgrade"]').text()).toContain('无')
    none.unmount()
  })

  it('shows the step and a progress bar for the upgrade in progress', async () => {
    const wrapper = await mountPanel(device({ activeUpgrade: active() }))
    const text = wrapper.find('[data-test="active-upgrade"]').text()
    expect(text).toContain('1.1.0')
    expect(text).toContain('下载中')
    expect(wrapper.find('[data-test="upgrade-progress"]').text()).toContain('50%')
    wrapper.unmount()

    const waiting = await mountPanel(device({ activeUpgrade: active({ state: 'NOTIFIED', step: null, percent: null }) }))
    expect(waiting.find('[data-test="active-upgrade"]').text()).toContain('等待设备响应')
    waiting.unmount()
  })

  it('refreshes every 3 seconds while an upgrade is in progress and stops after it ends', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    vi.mocked(deviceApi.get).mockResolvedValue(device({ activeUpgrade: active({ step: 'INSTALLING', percent: 100 }) }))
    const wrapper = await mountPanel(device({ activeUpgrade: active() }))
    expect(otaUpgradeApi.list).toHaveBeenCalledTimes(1)

    await vi.advanceTimersByTimeAsync(3000)
    expect(deviceApi.get).toHaveBeenCalledTimes(1)
    expect(otaUpgradeApi.list).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="active-upgrade"]').text()).toContain('安装中')
    expect(wrapper.emitted('updated')).toHaveLength(1)

    // 升级成功：设备视图不再有进行中的升级、版本变为目标版本，之后不再刷新
    vi.mocked(deviceApi.get).mockResolvedValue(device({ activeUpgrade: null, firmwareVersion: '1.1.0' }))
    await vi.advanceTimersByTimeAsync(3000)
    expect(deviceApi.get).toHaveBeenCalledTimes(2)
    await vi.advanceTimersByTimeAsync(15000)
    expect(deviceApi.get).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="firmware-version"]').text()).toBe('1.1.0')
    expect(wrapper.find('[data-test="active-upgrade"]').text()).toContain('无')
    wrapper.unmount()
  })

  it('marks the package of the current version as not selectable and issues the chosen one', async () => {
    vi.mocked(otaUpgradeApi.issue).mockResolvedValue(upgrade('NOTIFIED', { id: 'u-new' }))
    const wrapper = await mountPanel()
    await button(wrapper, '升级固件')!.trigger('click')
    await settle()
    expect(firmwareApi.list).toHaveBeenCalledWith('pk1', 1, 100)

    const same = wrapper.find('[data-test="package-1"]')
    expect(same.text()).toContain('已是此版本')
    expect(same.find('input').attributes('disabled')).toBeDefined()
    const other = wrapper.find('[data-test="package-2"]')
    expect(other.find('input').attributes('disabled')).toBeUndefined()
    expect(other.text()).toContain('256.0 KiB')

    expect(wrapper.find('[data-test="upgrade-submit"]').attributes('disabled')).toBeDefined()
    await other.find('input').setValue(true)
    await settle()
    await wrapper.find('[data-test="upgrade-submit"]').trigger('click')
    await settle()
    expect(otaUpgradeApi.issue).toHaveBeenCalledWith('dk1', { packageId: 2, timeoutMinutes: 60 })
    expect(wrapper.find('[data-test="active-upgrade"]').text()).toContain('等待设备响应')
    wrapper.unmount()
  })

  it('shows issue errors in Chinese', async () => {
    vi.mocked(otaUpgradeApi.issue).mockRejectedValue(apiError(503, 'OTA_NOT_CONFIGURED', 'x'))
    const wrapper = await mountPanel()
    await button(wrapper, '升级固件')!.trigger('click')
    await settle()
    await wrapper.find('[data-test="package-2"]').find('input').setValue(true)
    await settle()
    await wrapper.find('[data-test="upgrade-submit"]').trigger('click')
    await settle()
    expect(ElMessage.error).toHaveBeenCalledWith(expect.stringContaining('未配置固件下载地址'))
    wrapper.unmount()
  })

  it('disables 升级固件 with a hint when the device is offline', async () => {
    const wrapper = await mountPanel(device({ online: false }))
    expect(button(wrapper, '升级固件')!.attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('设备离线，无法升级固件')
    wrapper.unmount()
  })

  it('confirms 取消升级 noting that an installation already started on the device is not undone', async () => {
    vi.mocked(otaUpgradeApi.cancel).mockResolvedValue(upgrade('CANCELLED', { id: 'u-1' }))
    vi.mocked(deviceApi.get).mockResolvedValue(device())
    const wrapper = await mountPanel(device({ activeUpgrade: active() }))
    await button(wrapper, '取消升级')!.trigger('click')
    await settle()
    const message = vi.mocked(ElMessageBox.confirm).mock.calls[0]![0] as string
    expect(message).toContain('不会撤回设备上已开始的安装')
    expect(otaUpgradeApi.cancel).toHaveBeenCalledWith('dk1', 'u-1')
    expect(button(wrapper, '取消升级')).toBeUndefined()
    wrapper.unmount()
  })

  it('hides every action from a read-only identity and on a retired device', async () => {
    const viewer = await mountPanel(device({ activeUpgrade: active() }), false)
    expect(button(viewer, '升级固件')).toBeUndefined()
    expect(button(viewer, '取消升级')).toBeUndefined()
    expect(viewer.text()).toContain('下载中')
    viewer.unmount()

    const retired = await mountPanel(device({ status: 'RETIRED', online: false }), true)
    expect(button(retired, '升级固件')).toBeUndefined()
    retired.unmount()
  })

  it('lists upgrade records in Chinese with the device reply of a failure', async () => {
    vi.mocked(otaUpgradeApi.list).mockResolvedValue(
      page([
        upgrade('NOTIFIED'),
        upgrade('IN_PROGRESS', { step: 'VERIFYING', percent: 100 }),
        upgrade('SUCCEEDED'),
        upgrade('FAILED', { deviceCode: 3, deviceMessage: '存储空间不足' }),
        upgrade('TIMED_OUT', { reason: 'NO_ACK' }),
        upgrade('CANCELLED', { reason: 'SUPERSEDED' }),
      ]),
    )
    const wrapper = await mountPanel()
    const text = wrapper.find('[data-test="upgrade-table"]').text()
    for (const label of ['已通知', '升级中', '成功', '失败', '结果未知', '已取消']) {
      expect(text).toContain(label)
    }
    expect(text).toContain('3 存储空间不足')
    expect(text).toContain('设备未响应升级')
    expect(text).toContain('已被新的升级取代')
    expect(text).toContain('1.0.0 → 1.1.0')
    wrapper.unmount()
  })

  it('shows Chinese text for 409 SUB_DEVICE_VIA_GATEWAY when issuing (V0.4-D)', async () => {
    vi.mocked(otaUpgradeApi.issue).mockRejectedValue(apiError(409, 'SUB_DEVICE_VIA_GATEWAY', 'x'))
    const wrapper = await mountPanel()
    await button(wrapper, '升级固件')!.trigger('click')
    await settle()
    await wrapper.find('[data-test="package-2"]').find('input').setValue(true)
    await settle()
    await wrapper.find('[data-test="upgrade-submit"]').trigger('click')
    await settle()
    expect(ElMessage.error).toHaveBeenCalledWith(expect.stringContaining('经网关接入'))
    wrapper.unmount()
  })

  it('renders in English with the upgrade dialog and the cancel prompt', async () => {
    setLocale('en', { persist: false })
    vi.mocked(otaUpgradeApi.list).mockResolvedValue(page([upgrade('TIMED_OUT', { reason: 'NO_ACK' })]))
    vi.mocked(firmwareApi.list).mockResolvedValue(page([pkg(1, '1.0.0'), pkg(2, '1.1.0')]))
    vi.mocked(ElMessageBox.confirm).mockRejectedValue('cancel')
    const wrapper = await mountPanel(device({ activeUpgrade: active() }))

    for (const s of ['Current firmware version: ', 'Version changed: ', 'Upgrade in progress: ', 'Upgrading to ', 'Downloading', 'Result unknown', 'Device did not respond', 'Device reply']) {
      expect(wrapper.text()).toContain(s)
    }
    await button(wrapper, 'Cancel upgrade')!.trigger('click')
    await settle()
    const [message, title, options] = vi.mocked(ElMessageBox.confirm).mock.calls[0]
    expect(message).toContain('is not revoked')
    expect(title).toBe('Cancel upgrade')
    expect(options).toMatchObject({ confirmButtonText: 'Cancel upgrade', cancelButtonText: 'Back' })

    await button(wrapper, 'Upgrade firmware')!.trigger('click')
    await settle()
    for (const s of ['(already this version)', 'Validity', 'minutes', 'Start upgrade']) {
      expect(document.body.textContent).toContain(s)
    }
    wrapper.unmount()
  })
})
