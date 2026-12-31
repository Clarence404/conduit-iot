/**
 * BatchJobCreateView 组件测试：选产品与范围后调用预览并显示台数（预览错误码显示中文）、两种类型的内容表单（设期望值不提供清除、
 * 调用服务按参数定义生成控件）、灰度比例换算台数、开始前的确认框要点、创建请求体、创建错误码显示中文、
 * 从失败任务预填（fromJobId）、无创建权限时不显示向导。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessageBox } from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import BatchJobCreateView from './BatchJobCreateView.vue'
import { batchJobApi } from '@/api/batchJobs'
import { setLocale } from '@/i18n'
import { productApi } from '@/api/products'
import { thingModelApi } from '@/api/thingModel'
import { serviceApi } from '@/api/services'
import { firmwareApi } from '@/api/ota'
import { assetApi, projectApi, siteApi } from '@/api/organization'
import type { PropertyView, Role, ServiceView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { job } from './batchTestData'

vi.mock('@/api/batchJobs', () => ({
  batchJobApi: { preview: vi.fn(), create: vi.fn(), list: vi.fn(), get: vi.fn(), items: vi.fn(), pause: vi.fn(), resume: vi.fn(), cancel: vi.fn() },
}))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn() } }))
vi.mock('@/api/thingModel', () => ({ thingModelApi: { list: vi.fn() } }))
vi.mock('@/api/services', () => ({ serviceApi: { list: vi.fn() } }))
vi.mock('@/api/ota', () => ({ firmwareApi: { list: vi.fn(), upload: vi.fn(), remove: vi.fn() } }))
vi.mock('@/api/organization', () => ({
  projectApi: { list: vi.fn() },
  siteApi: { list: vi.fn() },
  assetApi: { list: vi.fn() },
}))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') } }
})

const writable: PropertyView = {
  identifier: 'powerLimit',
  name: '有功限值',
  dataType: 'INT',
  unit: '%',
  minValue: 0,
  maxValue: 100,
  decimals: null,
  enumItems: null,
  description: null,
  writable: true,
  createdAt: '2026-12-03T00:00:00Z',
  updatedAt: '2026-12-03T00:00:00Z',
}
const readOnly: PropertyView = { ...writable, identifier: 'power', name: '有功功率', writable: false }

const valve: ServiceView = {
  identifier: 'setValve',
  name: '阀门控制',
  description: null,
  timeoutSeconds: 10,
  createdAt: '2026-12-03T00:00:00Z',
  updatedAt: '2026-12-03T00:00:00Z',
  inputParams: [{ identifier: 'open', name: '开阀', dataType: 'BOOL', required: true, min: null, max: null, decimals: null, enumItems: null, unit: null }],
}

interface Vm {
  step: number
  scopeKind: string
  scopeCode: string
  jobType: string
  desiredSel: Record<string, boolean>
  desiredVals: Record<string, unknown>
  serviceId: string
  serviceVals: Record<string, unknown>
  canaryChoice: string
  jobName: string
}

function apiError(status: number, code: string, detail: string) {
  return new AxiosError('x', 'ERR', undefined, undefined, {
    status,
    data: { detail, code },
    statusText: '',
    headers: {},
    config: { headers: new AxiosHeaders() },
  })
}

async function mountView(url = '/batch-jobs/new?productKey=pk1', role: Role = 'TENANT_ADMIN') {
  const router = createTestRouter()
  await router.push(url)
  await router.isReady()
  const wrapper = mount(BatchJobCreateView, {
    global: { plugins: [createTestPinia({ role }), router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, router, vm: wrapper.vm as unknown as Vm }
}

describe('BatchJobCreateView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(productApi.list).mockResolvedValue({
      items: [{ productKey: 'pk1', name: '光伏逆变器', description: null, codec: 'standard-json', nodeType: 'DIRECT', protocol: 'MQTT', httpOfflineMinutes: 10, propertyCount: 2, deviceCount: 128, onlineCount: 100, createdAt: '2026-12-01T00:00:00Z' }],
      total: 1,
      page: 1,
      size: 100,
    })
    vi.mocked(projectApi.list).mockResolvedValue([
      { code: 'east', name: '华东示范项目', customerCode: null, status: 'ACTIVE', systemDefault: false, createdAt: '2026-12-01T00:00:00Z' },
    ])
    vi.mocked(siteApi.list).mockResolvedValue([])
    vi.mocked(assetApi.list).mockResolvedValue([])
    vi.mocked(thingModelApi.list).mockResolvedValue([writable, readOnly])
    vi.mocked(serviceApi.list).mockResolvedValue([valve])
    vi.mocked(firmwareApi.list).mockResolvedValue({
      items: [
        { id: 2, version: '1.1.0', fileName: 'inv-1.1.0.bin', size: 262144, sha256: 'a'.repeat(64), sign: null, signAlg: null, description: null, createdByName: 'admin', createdAt: '2026-12-04T08:00:00Z' },
      ],
      total: 1,
      page: 1,
      size: 100,
    })
    vi.mocked(batchJobApi.preview).mockResolvedValue({
      count: 128,
      sample: [{ deviceKey: 'dk1', name: '1号逆变器', online: true }],
    })
    vi.mocked(batchJobApi.create).mockResolvedValue(job({ id: 9 }))
  })
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('previews the target for the product and shows the device count and sample', async () => {
    const { wrapper } = await mountView()
    expect(batchJobApi.preview).toHaveBeenCalledWith({ productKey: 'pk1', target: {}, type: 'SET_DESIRED' })
    expect(wrapper.find('[data-test="preview-count"]').text()).toContain('128 台')
    expect(wrapper.find('[data-test="preview-sample"]').text()).toContain('1号逆变器')
  })

  it('re-previews with the chosen project scope', async () => {
    const { vm } = await mountView()
    vm.scopeKind = 'project'
    vm.scopeCode = 'east'
    await settle()
    expect(batchJobApi.preview).toHaveBeenLastCalledWith({ productKey: 'pk1', target: { projectCode: 'east' }, type: 'SET_DESIRED' })
  })

  it('shows preview error codes in Chinese and blocks the next step', async () => {
    vi.mocked(batchJobApi.preview).mockRejectedValue(apiError(400, 'TOO_MANY_TARGETS', 'x'))
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="preview-error"]').text()).toContain('超过单个任务的上限')
    expect(wrapper.find('[data-test="next"]').attributes('disabled')).toBeDefined()
  })

  it('lists only writable properties for desired values and offers no clearing', async () => {
    const { wrapper, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    expect(vm.step).toBe(1)
    expect(wrapper.find('[data-test="prop-powerLimit"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="prop-power"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('清除')
  })

  it('builds the service form from the parameter definitions', async () => {
    const { wrapper, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    vm.jobType = 'INVOKE_SERVICE'
    await settle()
    expect(vm.serviceId).toBe('setValve')
    expect(wrapper.find('[data-test="param-open"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="param-open"]').text()).toContain('开阀')
  })

  it('converts the canary percentage into a device count', async () => {
    const { wrapper, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    vm.desiredSel = { powerLimit: true }
    vm.desiredVals = { powerLimit: 80 }
    await settle()
    await wrapper.find('[data-test="next"]').trigger('click')
    vm.canaryChoice = '10'
    await settle()
    expect(vm.step).toBe(2)
    expect(wrapper.find('[data-test="canary-size"]').text()).toContain('13 台')
  })

  it('treats a canary not smaller than the device count as no canary and says so', async () => {
    vi.mocked(batchJobApi.preview).mockResolvedValue({ count: 1, sample: [{ deviceKey: 'dk1', name: '1号逆变器', online: true }] })
    const { wrapper, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    vm.desiredSel = { powerLimit: true }
    vm.desiredVals = { powerLimit: 80 }
    await settle()
    await wrapper.find('[data-test="next"]').trigger('click')
    vm.canaryChoice = '5'
    await settle()
    expect(wrapper.find('[data-test="canary-ignored"]').exists()).toBe(true)
    await wrapper.find('[data-test="submit"]').trigger('click')
    await settle()
    expect(batchJobApi.create).toHaveBeenCalledWith(expect.objectContaining({ canarySize: 0 }))
  })

  it('pages through all products', async () => {
    const mk = (n: number) => ({ productKey: `p${n}`, name: `产品${n}`, description: null, codec: 'standard-json', nodeType: 'DIRECT' as const, protocol: 'MQTT' as const, httpOfflineMinutes: 10, propertyCount: 0, deviceCount: 0, onlineCount: 0, createdAt: '2026-12-01T00:00:00Z' })
    vi.mocked(productApi.list)
      .mockResolvedValueOnce({ items: Array.from({ length: 100 }, (_, i) => mk(i)), total: 130, page: 1, size: 100 })
      .mockResolvedValueOnce({ items: Array.from({ length: 30 }, (_, i) => mk(100 + i)), total: 130, page: 2, size: 100 })
    await mountView('/batch-jobs/new')
    expect(productApi.list).toHaveBeenCalledWith(1, 100)
    expect(productApi.list).toHaveBeenCalledWith(2, 100)
  })

  it('lists properties dropped from the prefill because they are no longer writable', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(job({ id: 7, payload: { desired: { powerLimit: 80, oldProp: 1 } } }))
    const { wrapper, vm } = await mountView('/batch-jobs/new?fromJobId=7')
    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="dropped-props"]').text()).toContain('oldProp')
    expect(wrapper.find('[data-test="dropped-props"]').text()).not.toContain('powerLimit')
    expect(vm.desiredSel).toEqual({ powerLimit: true })
    expect(vm.desiredVals).toEqual({ powerLimit: 80 })
  })

  it('asks for confirmation with the key points and creates the job', async () => {
    const { wrapper, router, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    vm.desiredSel = { powerLimit: true }
    vm.desiredVals = { powerLimit: 80 }
    await settle()
    await wrapper.find('[data-test="next"]').trigger('click')
    vm.canaryChoice = '10'
    await settle()
    expect(vm.jobName).toContain('设期望值')
    expect(vm.jobName).toContain('128 台')
    await wrapper.find('[data-test="submit"]').trigger('click')
    await settle()
    const message = String(vi.mocked(ElMessageBox.confirm).mock.calls[0][0])
    expect(message).toContain('128 台')
    expect(message).toContain('首批 13 台')
    expect(message).toContain('失败率超过 20%')
    expect(batchJobApi.create).toHaveBeenCalledWith(
      expect.objectContaining({
        type: 'SET_DESIRED',
        productKey: 'pk1',
        target: {},
        payload: { desired: { powerLimit: 80 } },
        rate: 10,
        canarySize: 13,
        failureThreshold: 20,
        deadlineHours: 24,
      }),
    )
    expect(router.currentRoute.value.name).toBe('batch-job-detail')
    expect(router.currentRoute.value.params.id).toBe('9')
  })

  it('creates a service job with only the filled parameters', async () => {
    const { wrapper, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    vm.jobType = 'INVOKE_SERVICE'
    await settle()
    vm.serviceVals = { open: true }
    await settle()
    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="submit"]').trigger('click')
    await settle()
    expect(batchJobApi.create).toHaveBeenCalledWith(
      expect.objectContaining({ type: 'INVOKE_SERVICE', payload: { service: 'setValve', params: { open: true } }, canarySize: 0 }),
    )
  })

  it('shows create error codes in Chinese', async () => {
    vi.mocked(batchJobApi.create).mockRejectedValue(apiError(409, 'TOO_MANY_ACTIVE_JOBS', 'x'))
    const { wrapper, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    vm.desiredSel = { powerLimit: true }
    vm.desiredVals = { powerLimit: 80 }
    await settle()
    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="submit"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="submit-error"]').text()).toContain('已达上限')
  })

  it('does not create when the confirmation is dismissed', async () => {
    vi.mocked(ElMessageBox.confirm).mockRejectedValueOnce('cancel')
    const { wrapper, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    vm.desiredSel = { powerLimit: true }
    vm.desiredVals = { powerLimit: 80 }
    await settle()
    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="submit"]').trigger('click')
    await settle()
    expect(batchJobApi.create).not.toHaveBeenCalled()
  })

  it('prefills from a previous job targeting its failed and unknown devices', async () => {
    vi.mocked(batchJobApi.get).mockResolvedValue(job({ id: 7, type: 'INVOKE_SERVICE', payload: { service: 'setValve', params: { open: true } }, rate: 5, canarySize: 0, failureThreshold: 30 }))
    const { wrapper, vm } = await mountView('/batch-jobs/new?fromJobId=7')
    expect(batchJobApi.get).toHaveBeenCalledWith(7)
    expect(batchJobApi.preview).toHaveBeenCalledWith({ productKey: 'pk1', target: { fromJobId: 7, states: ['FAILED', 'UNKNOWN'] }, type: 'INVOKE_SERVICE' })
    expect(wrapper.find('[data-test="from-job"]').exists()).toBe(true)
    expect(vm.jobType).toBe('INVOKE_SERVICE')
    expect(vm.serviceVals).toEqual({ open: true })
  })

  it('offers 批量轮换密钥 with no content form, a protocol hint, and previews with the type (V0.4-B)', async () => {
    const { wrapper, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="type-rotate"]').trigger('click')
    await settle()

    expect(vm.jobType).toBe('ROTATE_SECRET')
    expect(wrapper.find('[data-test="rotate-hint"]').text()).toContain('设备需支持在线轮换')
    expect(wrapper.find('[data-test="prop-powerLimit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="param-open"]').exists()).toBe(false)
    // 类型决定圈选用哪个权限点：预览请求带上类型
    expect(batchJobApi.preview).toHaveBeenLastCalledWith({ productKey: 'pk1', target: {}, type: 'ROTATE_SECRET' })
    expect(wrapper.find('[data-test="next"]').attributes('disabled')).toBeUndefined()

    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    expect(vm.jobName).toContain('轮换密钥')
    await wrapper.find('[data-test="submit"]').trigger('click')
    await settle()
    expect(batchJobApi.create).toHaveBeenCalledWith(expect.objectContaining({ type: 'ROTATE_SECRET', payload: {} }))
  })

  it('offers 批量升级固件 with a package choice and a timeout, and submits {packageId, timeoutMinutes} (V0.4-C)', async () => {
    const { wrapper, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="type-upgrade"]').trigger('click')
    await settle()

    expect(vm.jobType).toBe('UPGRADE_FIRMWARE')
    expect(firmwareApi.list).toHaveBeenCalledWith('pk1', 1, 100)
    expect(batchJobApi.preview).toHaveBeenLastCalledWith({ productKey: 'pk1', target: {}, type: 'UPGRADE_FIRMWARE' })
    expect(wrapper.find('[data-test="prop-powerLimit"]').exists()).toBe(false)
    const choice = wrapper.find('[data-test="package-2"]')
    expect(choice.text()).toContain('1.1.0')
    expect(choice.text()).toContain('256.0 KiB')
    expect(wrapper.find('[data-test="upgrade-timeout"]').exists()).toBe(true)
    // 没选包不能下一步
    expect(wrapper.find('[data-test="next"]').attributes('disabled')).toBeDefined()
    await choice.find('input').setValue(true)
    await settle()
    expect(wrapper.find('[data-test="next"]').attributes('disabled')).toBeUndefined()

    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    expect(vm.jobName).toContain('升级固件')
    expect(vm.jobName).toContain('1.1.0')
    await wrapper.find('[data-test="submit"]').trigger('click')
    await settle()
    expect(batchJobApi.create).toHaveBeenCalledWith(
      expect.objectContaining({ type: 'UPGRADE_FIRMWARE', payload: { packageId: 2, timeoutMinutes: 60 } }),
    )
  })

  it('blocks a firmware job when the platform has no download URL (503 OTA_NOT_CONFIGURED on preview)', async () => {
    const { wrapper, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    vi.mocked(batchJobApi.preview).mockRejectedValue(apiError(503, 'OTA_NOT_CONFIGURED', 'x'))
    await wrapper.find('[data-test="type-upgrade"]').trigger('click')
    await settle()

    expect(vm.jobType).toBe('UPGRADE_FIRMWARE')
    expect(wrapper.find('[data-test="upgrade-preview-error"]').text()).toContain('未配置固件下载地址')
    await wrapper.find('[data-test="package-2"] input').setValue(true)
    await settle()
    expect(wrapper.find('[data-test="next"]').attributes('disabled')).toBeDefined()
  })

  it('loads firmware packages only for the firmware type, so a package-list failure leaves the other types usable (V0.4-C)', async () => {
    vi.mocked(firmwareApi.list).mockRejectedValue(apiError(503, 'SERVICE_UNAVAILABLE', 'x'))
    const { wrapper, vm } = await mountView()
    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    expect(firmwareApi.list).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="prop-powerLimit"]').exists()).toBe(true)
    vm.jobType = 'INVOKE_SERVICE'
    await settle()
    expect(vm.serviceId).toBe('setValve')
    expect(wrapper.find('[data-test="param-open"]').exists()).toBe(true)

    await wrapper.find('[data-test="type-upgrade"]').trigger('click')
    await settle()
    expect(firmwareApi.list).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-test="packages-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="next"]').attributes('disabled')).toBeDefined()

    vm.jobType = 'SET_DESIRED'
    await settle()
    expect(wrapper.find('[data-test="prop-powerLimit"]').exists()).toBe(true)

    vi.mocked(firmwareApi.list).mockResolvedValue({ items: [{ id: 2, version: '1.1.0', fileName: 'inv-1.1.0.bin', size: 262144, sha256: 'a'.repeat(64), sign: null, signAlg: null, description: null, createdByName: 'admin', createdAt: '2026-12-04T08:00:00Z' }], total: 1, page: 1, size: 100 })
    vm.jobType = 'UPGRADE_FIRMWARE'
    await settle()
    expect(wrapper.find('[data-test="packages-error"]').exists()).toBe(true)
    await wrapper.find('[data-test="packages-retry"]').trigger('click')
    await settle()
    expect(wrapper.find('[data-test="packages-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="package-2"]').exists()).toBe(true)
  })

  it('shows no wizard to users without manage permission', async () => {
    const { wrapper } = await mountView('/batch-jobs/new', 'TENANT_VIEWER')
    expect(wrapper.find('[data-test="no-permission"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="next"]').exists()).toBe(false)
  })

  it('renders every wizard step and the confirmation in English', async () => {
    setLocale('en', { persist: false })
    const { wrapper, vm } = await mountView()
    let text = wrapper.text()
    for (const s of ['New Batch Job', 'Select devices', 'Set content', 'Execution', 'Product', 'Scope', 'All devices', 'Device key', 'Online', 'Next']) {
      expect(text).toContain(s)
    }
    expect(wrapper.find('[data-test="preview-count"]').text().replace(/\s+/g, ' ')).toBe('Devices to be affected: 128')

    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    text = wrapper.text()
    for (const s of ['Set desired values', 'Call service', 'Rotate secrets', 'Upgrade firmware', 'Previous']) expect(text).toContain(s)
    vm.jobType = 'ROTATE_SECRET'
    await settle()
    expect(wrapper.find('[data-test="rotate-hint"]').text()).toContain('online rotation protocol')
    vm.jobType = 'UPGRADE_FIRMWARE'
    await settle()
    expect(wrapper.find('[data-test="upgrade-hint"]').text()).toContain('OTA protocol')
    expect(wrapper.text()).toContain('Firmware package')
    expect(wrapper.text()).toContain('Per-device validity')
    vm.jobType = 'INVOKE_SERVICE'
    await settle()
    expect(wrapper.text()).toContain('Timeout: 10 s')
    vm.jobType = 'SET_DESIRED'
    vm.desiredSel = { powerLimit: true }
    vm.desiredVals = { powerLimit: 80 }
    await settle()

    await wrapper.find('[data-test="next"]').trigger('click')
    vm.canaryChoice = '10'
    await settle()
    text = wrapper.text()
    for (const s of ['Execution rate', 'First batch (canary)', 'Failure threshold', 'Deadline', 'Job name', 'Start']) expect(text).toContain(s)
    expect(wrapper.find('[data-test="canary-size"]').text()).toContain('First batch of 13')
    expect(vm.jobName).toBe('Set desired values: 有功限值 = 80 (All devices, 128 devices)')
    await wrapper.find('[data-test="submit"]').trigger('click')
    await settle()
    const [message, title, options] = vi.mocked(ElMessageBox.confirm).mock.calls[0]
    expect(message).toContain('pauses after the first batch of 13')
    expect(title).toBe('Start batch job')
    expect(options).toMatchObject({ confirmButtonText: 'Start', cancelButtonText: 'Cancel' })
  })

  it('shows preview error codes in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(batchJobApi.preview).mockRejectedValue(apiError(400, 'TOO_MANY_TARGETS', 'x'))
    const { wrapper } = await mountView()
    expect(wrapper.find('[data-test="preview-error"]').text()).toContain('limit of a single job')
  })


  it('uses the singular in English for one device and one device per second', async () => {
    setLocale('en', { persist: false })
    vi.mocked(batchJobApi.preview).mockResolvedValue({ count: 1, sample: [{ deviceKey: 'dk1', name: '1号逆变器', online: true }] })
    vi.mocked(batchJobApi.get).mockResolvedValue(job({ id: 7, type: 'ROTATE_SECRET', payload: {}, rate: 1 }))
    const { wrapper, vm } = await mountView('/batch-jobs/new?fromJobId=7')
    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    await wrapper.find('[data-test="next"]').trigger('click')
    await settle()
    expect(wrapper.text()).toContain('device/s')
    expect(wrapper.text()).not.toContain('devices/s')
    await wrapper.find('[data-test="submit"]').trigger('click')
    await settle()
    const message = String(vi.mocked(ElMessageBox.confirm).mock.calls[0][0])
    expect(message).toContain('on 1 device of')
    expect(message).toContain('execution rate 1 device/s')
  })

})
