/**
 * ReportScheduleDialog 组件测试（V0.6-C spec 4.1、7.1、11）：编辑时类型只读；按类型切换参数区（告警汇总级别多选、设备状态说明「生成时刻的
 * 设备状态快照」、遥测产品 → 设备 → 测点）；设备 20 台、测点 8 个、收件人 20 个、另填邮箱 10 个选满后禁用继续选择并提示；遥测测点不含 TEXT；
 * 站点范围预填站点时区；未填邮箱的候选人标注；另填邮箱外发提示；保存提示；请求体结构；409 版本冲突提示并重新加载。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElSelect } from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import ReportScheduleDialog from './ReportScheduleDialog.vue'
import { setLocale } from '@/i18n'
import {
  createReportSchedule,
  getReportSchedule,
  reportRecipientCandidates,
  updateReportSchedule,
  type ReportType,
} from '@/api/reports'
import { siteApi } from '@/api/organization'
import { productApi } from '@/api/products'
import { deviceApi } from '@/api/devices'
import { loadProductProperties } from '@/utils/deviceProperties'
import type { OrgRef } from '@/api/types'
import { createTestPinia, settle } from '@/test/viewTestUtils'
import { schedule } from '@/views/reportTestData'

vi.mock('@/api/reports', () => ({
  getReportSchedule: vi.fn(),
  createReportSchedule: vi.fn(),
  updateReportSchedule: vi.fn(),
  reportRecipientCandidates: vi.fn(),
}))
vi.mock('@/api/organization', () => ({
  organizationApi: { tree: vi.fn().mockResolvedValue({ nodes: [], nodeCount: 0 }) },
  projectApi: { list: vi.fn() },
  siteApi: { list: vi.fn() },
  assetApi: { list: vi.fn() },
}))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn() } }))
vi.mock('@/api/devices', () => ({ deviceApi: { list: vi.fn() } }))
vi.mock('@/utils/deviceProperties', () => ({ loadProductProperties: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessage: { success: vi.fn(), warning: vi.fn(), error: vi.fn() } }
})

type Form = {
  name: string
  description: string
  type: ReportType
  scope: OrgRef | null
  frequency: string
  weekday: number | null
  sendTime: string
  timezone: string
  severities: string[]
  productKey: string
  deviceKeys: string[]
  properties: string[]
  recipients: string[]
  extraEmails: string[]
}
type Vm = {
  form: Form
  propertyOptions: { value: string; label: string }[]
  recipientOptions: { value: string; label: string; noEmail: boolean }[]
  formError: string
  save(): Promise<void>
}

function prop(identifier: string, dataType: string) {
  return { identifier, name: identifier, dataType, unit: null, minValue: null, maxValue: null, decimals: null, enumItems: null, description: null, writable: false, createdAt: '', updatedAt: '' }
}

function conflict(): AxiosError {
  const config = { headers: new AxiosHeaders() }
  return new AxiosError('fail', 'ERR_BAD_REQUEST', config, null, {
    status: 409, statusText: '', headers: {}, config,
    data: { code: 'REPORT_VERSION_CONFLICT', detail: '已被修改', version: 4, updatedByName: '张三' },
  })
}

async function mountDialog(scheduleId: number | null = null) {
  const wrapper = mount(ReportScheduleDialog, {
    props: { modelValue: true, scheduleId },
    global: { plugins: [createTestPinia(), ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, vm: wrapper.vm as unknown as Vm }
}

/** data-test 对应 el-select 的 multipleLimit */
function selectLimit(wrapper: ReturnType<typeof mount>, test: string): number | undefined {
  const s = wrapper.findAllComponents(ElSelect).find((c) => c.attributes('data-test') === test)
  return s?.props('multipleLimit') as number | undefined
}

const text = () => document.body.textContent ?? ''

describe('ReportScheduleDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    document.body.innerHTML = ''
    vi.mocked(siteApi.list).mockResolvedValue([
      { code: 's1', name: '东区', projectCode: 'p1', timezone: 'Europe/Berlin', status: 'ACTIVE', systemDefault: false, createdAt: '' },
    ])
    vi.mocked(productApi.list).mockResolvedValue({ items: [{ productKey: 'pk1', name: '逆变器' } as never], total: 1, page: 1, size: 100 })
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [{ deviceKey: 'd1', name: '一号' } as never], total: 1, page: 1, size: 20 })
    vi.mocked(loadProductProperties).mockResolvedValue([prop('pac', 'DOUBLE'), prop('note', 'TEXT'), prop('on', 'BOOL')] as never)
    vi.mocked(reportRecipientCandidates).mockResolvedValue([
      { username: 'zhang', displayName: '张三', hasEmail: true },
      { username: 'li', displayName: '李四', hasEmail: false },
    ])
  })

  it('makes the type read-only when editing', async () => {
    vi.mocked(getReportSchedule).mockResolvedValue(schedule())
    const { vm } = await mountDialog(1)
    expect(getReportSchedule).toHaveBeenCalledWith(1)
    expect(vm.form.name).toBe('告警周报')
    expect(document.querySelector('[data-test="type-readonly"]')?.textContent).toContain('告警汇总')
    expect(document.querySelector('[data-test="type"]')).toBeNull()
  })

  it('switches the params section by type', async () => {
    const { vm } = await mountDialog()
    expect(document.querySelector('[data-test="type"]')).not.toBeNull()
    vm.form.type = 'ALARM_SUMMARY'
    await settle()
    expect(document.querySelector('[data-test="params-alarm"]')?.textContent).toContain('紧急')
    vm.form.type = 'DEVICE_STATUS'
    await settle()
    expect(document.querySelector('[data-test="params-device"]')?.textContent).toContain('生成时刻的设备状态快照')
    vm.form.type = 'TELEMETRY'
    await settle()
    expect(document.querySelector('[data-test="params-telemetry"]')).not.toBeNull()
    expect(document.querySelector('[data-test="params-alarm"]')).toBeNull()
  })

  it('lists only non-TEXT properties for telemetry and loads devices by product and scope', async () => {
    const { vm } = await mountDialog()
    vm.form.type = 'TELEMETRY'
    vm.form.scope = { type: 'SITE', code: 's1' }
    vm.form.productKey = 'pk1'
    await settle()
    expect(loadProductProperties).toHaveBeenCalledWith('pk1')
    expect(vm.propertyOptions.map((o) => o.value)).toEqual(['pac', 'on'])
    expect(deviceApi.list).toHaveBeenCalledWith(expect.objectContaining({ productKey: 'pk1', siteCode: 's1', page: 1, size: 20 }))
  })

  it('disables further selection at the limits and says so', async () => {
    const { wrapper, vm } = await mountDialog()
    vm.form.type = 'TELEMETRY'
    vm.form.productKey = 'pk1'
    await settle()
    expect(selectLimit(wrapper, 'devices')).toBe(20)
    expect(selectLimit(wrapper, 'properties')).toBe(8)
    expect(selectLimit(wrapper, 'recipients')).toBe(20)
    expect(selectLimit(wrapper, 'extra-emails')).toBe(10)
    expect(document.querySelector('[data-test="limit-devices"]')).toBeNull()

    vm.form.deviceKeys = Array.from({ length: 20 }, (_, i) => `d${i}`)
    vm.form.properties = Array.from({ length: 8 }, (_, i) => `p${i}`)
    vm.form.recipients = Array.from({ length: 20 }, (_, i) => `u${i}`)
    vm.form.extraEmails = Array.from({ length: 10 }, (_, i) => `a${i}@example.net`)
    await settle()
    expect(document.querySelector('[data-test="limit-devices"]')?.textContent).toContain('20')
    expect(document.querySelector('[data-test="limit-properties"]')?.textContent).toContain('8')
    expect(document.querySelector('[data-test="limit-recipients"]')?.textContent).toContain('20')
    expect(document.querySelector('[data-test="limit-emails"]')?.textContent).toContain('10')
  })

  it('drops selected devices outside the new scope when the scope changes and says so', async () => {
    const { vm } = await mountDialog()
    vm.form.type = 'TELEMETRY'
    vm.form.productKey = 'pk1'
    await settle()
    vm.form.deviceKeys = ['d1', 'd2']
    await settle()
    // 新范围下只查得到 d1
    vi.mocked(deviceApi.list).mockImplementation(async (q) => ({
      items: q.keyword === 'd1' ? [{ deviceKey: 'd1', name: '一号' } as never] : [],
      total: q.keyword === 'd1' ? 1 : 0, page: 1, size: 100,
    }))
    vm.form.scope = { type: 'SITE', code: 's1' }
    await settle()
    expect(deviceApi.list).toHaveBeenCalledWith(expect.objectContaining({ productKey: 'pk1', keyword: 'd2', siteCode: 's1' }))
    expect(vm.form.deviceKeys).toEqual(['d1'])
    expect(document.querySelector('[data-test="devices-pruned"]')?.textContent).toContain('已移除 1 台不在新范围内的设备')
  })

  it('prefills the site time zone when a site scope is chosen', async () => {
    const { vm } = await mountDialog()
    expect(vm.form.timezone).toBe('Asia/Shanghai')
    vm.form.scope = { type: 'SITE', code: 's1' }
    await settle()
    expect(vm.form.timezone).toBe('Europe/Berlin')
  })

  it('marks candidates without an email and warns about external addresses', async () => {
    const { vm } = await mountDialog()
    expect(reportRecipientCandidates).toHaveBeenCalledWith(expect.objectContaining({ type: 'ALARM_SUMMARY', scopeType: 'TENANT' }))
    const li = vm.recipientOptions.find((o) => o.value === 'li')!
    expect(li.noEmail).toBe(true)
    expect(li.label).toContain('李四')
    expect(vm.recipientOptions.find((o) => o.value === 'zhang')!.noEmail).toBe(false)
    expect(text()).toContain('未填邮箱，收不到')
    expect(text()).toContain('报表内容将发送到平台外的地址')
    expect(text()).toContain('保存后报表将以你的权限生成')
  })

  it('creates with the request body built from the form', async () => {
    vi.mocked(createReportSchedule).mockResolvedValue(schedule({ id: 9 }))
    const { wrapper, vm } = await mountDialog()
    Object.assign(vm.form, {
      name: ' 逆变器日报 ', type: 'TELEMETRY', scope: { type: 'PROJECT', code: 'p1' }, frequency: 'DAILY', weekday: 3,
      sendTime: '07:30', timezone: 'Asia/Shanghai', productKey: 'pk1', deviceKeys: ['d1'], properties: ['pac'],
      recipients: ['zhang'], extraEmails: ['ops@example.com'],
    })
    await vm.save()
    expect(createReportSchedule).toHaveBeenCalledWith({
      name: '逆变器日报', description: null, type: 'TELEMETRY',
      params: { productKey: 'pk1', deviceKeys: ['d1'], properties: ['pac'] },
      scope: { type: 'PROJECT', projectCode: 'p1' }, frequency: 'DAILY', weekday: null, sendTime: '07:30',
      timezone: 'Asia/Shanghai', recipients: ['zhang'], extraEmails: ['ops@example.com'],
    })
    expect(wrapper.emitted('saved')?.[0]).toEqual([schedule({ id: 9 })])
  })

  it('validates telemetry devices and email format before saving', async () => {
    const { vm } = await mountDialog()
    Object.assign(vm.form, { name: '日报', type: 'TELEMETRY', productKey: 'pk1', deviceKeys: [], properties: ['pac'] })
    await vm.save()
    expect(createReportSchedule).not.toHaveBeenCalled()
    expect(vm.formError).toContain('设备')
    Object.assign(vm.form, { type: 'DEVICE_STATUS', extraEmails: ['not-an-email'] })
    await vm.save()
    expect(createReportSchedule).not.toHaveBeenCalled()
    expect(vm.formError).toContain('邮箱')
    // 与服务端同一正则：含 , ; < > 的地址就地拒绝
    Object.assign(vm.form, { extraEmails: ['a,b@example.com'] })
    await vm.save()
    expect(createReportSchedule).not.toHaveBeenCalled()
    expect(vm.formError).toContain('邮箱')
  })

  it('reloads on a version conflict and tells who changed it', async () => {
    vi.mocked(getReportSchedule).mockResolvedValueOnce(schedule()).mockResolvedValueOnce(schedule({ version: 4, name: '告警周报（新）' }))
    vi.mocked(updateReportSchedule).mockRejectedValue(conflict())
    const { vm } = await mountDialog(1)
    await vm.save()
    await settle()
    expect(updateReportSchedule).toHaveBeenCalledWith(1, expect.objectContaining({ expectedVersion: 3, type: 'ALARM_SUMMARY', params: {} }))
    expect(getReportSchedule).toHaveBeenCalledTimes(2)
    expect(ElMessage.warning).toHaveBeenCalledWith(expect.stringContaining('张三'))
    expect(vm.form.name).toBe('告警周报（新）')
  })

  it('renders the dialog in English', async () => {
    setLocale('en', { persist: false })
    const { vm } = await mountDialog()
    for (const x of ['New report', 'Name', 'Description', 'Type', 'Scope', 'Frequency', 'Time zone', 'Severity', 'Recipients', 'Extra emails', 'Alarm summary', 'Weekly', 'Cancel', 'Save']) {
      expect(text()).toContain(x)
    }
    vm.form.type = 'TELEMETRY'
    await settle()
    expect(text()).toContain('Properties')
    expect(vm.recipientOptions[0].label).toBe('张三 (zhang)')
    vm.form.name = ''
    await vm.save()
    expect(vm.formError).toBe('The name must be 1 to 64 characters')
    setLocale('zh-CN', { persist: false })
    expect(vm.formError).toBe('名称须为 1～64 字')
  }, 15_000)

})
