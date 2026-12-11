/**
 * AlarmRuleDialog 组件测试（V0.5-B spec 3、9）：按类型切换参数区与判断说明、属性下拉只列允许的类型
 * （阈值排除 TEXT、按日只列数值）、BOOL / ENUM 的比较符只剩等于 / 不等于、另填邮箱个数与格式就地提示、提交的请求体结构。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import AlarmRuleDialog from './AlarmRuleDialog.vue'
import { createAlarmRule, updateAlarmRule } from '@/api/alarmRules'
import { thingModelApi } from '@/api/thingModel'
import { productApi } from '@/api/products'
import { projectApi, siteApi } from '@/api/organization'
import { settle } from '@/test/viewTestUtils'
import { rule } from '@/views/alarmRuleTestData'

vi.mock('@/api/alarmRules', () => ({ createAlarmRule: vi.fn(), updateAlarmRule: vi.fn() }))
vi.mock('@/api/thingModel', () => ({ thingModelApi: { list: vi.fn() } }))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn() } }))
vi.mock('@/api/organization', () => ({ projectApi: { list: vi.fn() }, siteApi: { list: vi.fn() } }))

type Form = {
  name: string
  type: 'THRESHOLD' | 'OFFLINE' | 'DAILY'
  severity: string
  productKey: string
  scope: 'ALL' | 'PROJECT' | 'SITE'
  scopeCode: string
  emails: string
  threshold: { property: string; op: string; value: string; durationMinutes: number; recoverMinutes: number }
  offline: { offlineMinutes: number }
  daily: { property: string; method: string; direction: string; limit: number }
}
type Vm = {
  form: Form
  propertyOptions: { identifier: string }[]
  opOptions: { value: string }[]
  emailError: string
  typeHint: string
  submit(): Promise<void>
}

function prop(identifier: string, dataType: string) {
  return { identifier, name: identifier, dataType, unit: null, minValue: null, maxValue: null, decimals: null, enumItems: null, description: null, writable: false, createdAt: '', updatedAt: '' }
}

async function mountDialog(ruleView = null as ReturnType<typeof rule> | null, productKey: string | undefined = 'pk1') {
  const wrapper = mount(AlarmRuleDialog, {
    props: { modelValue: true, rule: ruleView, productKey },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, vm: wrapper.vm as unknown as Vm }
}

describe('AlarmRuleDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    document.body.innerHTML = ''
    vi.mocked(thingModelApi.list).mockResolvedValue([
      prop('oilTemp', 'DOUBLE'), prop('count', 'INT'), prop('alarmFlag', 'BOOL'), prop('mode', 'ENUM'), prop('note', 'TEXT'),
    ] as never)
    vi.mocked(productApi.list).mockResolvedValue({ items: [], total: 0, page: 1, size: 100 })
    vi.mocked(projectApi.list).mockResolvedValue([])
    vi.mocked(siteApi.list).mockResolvedValue([])
    vi.mocked(createAlarmRule).mockResolvedValue(rule())
    vi.mocked(updateAlarmRule).mockResolvedValue(rule())
  })

  it('shows the matching hint for each rule type', async () => {
    const { vm } = await mountDialog()
    expect(vm.typeHint).toContain('持续时间由数据证明，上报间隔长的设备会更晚触发')
    vm.form.type = 'OFFLINE'
    await settle()
    expect(vm.typeHint).toContain('从规则生效后的下一次下线开始计算')
    expect(document.body.textContent).toContain('从规则生效后的下一次下线开始计算')
  })

  it('lists only allowed property types per rule type', async () => {
    const { vm } = await mountDialog()
    expect(vm.propertyOptions.map((p) => p.identifier)).toEqual(['oilTemp', 'count', 'alarmFlag', 'mode'])
    vm.form.type = 'DAILY'
    await settle()
    expect(vm.propertyOptions.map((p) => p.identifier)).toEqual(['oilTemp', 'count'])
  })

  it('restricts comparators to equals / not equals for BOOL and ENUM properties', async () => {
    const { vm } = await mountDialog()
    expect(vm.opOptions.map((o) => o.value)).toEqual(['GT', 'GE', 'LT', 'LE', 'EQ', 'NE'])
    vm.form.threshold.property = 'alarmFlag'
    await settle()
    expect(vm.opOptions.map((o) => o.value)).toEqual(['EQ', 'NE'])
    vm.form.threshold.property = 'mode'
    await settle()
    expect(vm.opOptions.map((o) => o.value)).toEqual(['EQ', 'NE'])
  })

  it('resets the comparator to EQ when switching from GT to a BOOL property', async () => {
    const { vm } = await mountDialog()
    vm.form.name = 'r'
    vm.form.threshold.property = 'oilTemp'
    vm.form.threshold.op = 'GT'
    await settle()
    vm.form.threshold.property = 'alarmFlag'
    await settle()
    expect(vm.form.threshold.op).toBe('EQ')
    vm.form.threshold.value = 'true'
    await vm.submit()
    expect(vi.mocked(createAlarmRule).mock.calls[0][0].params).toMatchObject({ op: 'EQ', value: true })
  })

  it('fixes a stored comparator that is invalid for the property type when editing', async () => {
    const { vm } = await mountDialog(rule({ params: { property: 'alarmFlag', op: 'GT', value: true, durationMinutes: 0, recoverMinutes: 0 } }))
    await settle()
    expect(vm.form.threshold.op).toBe('EQ')
  })

  it('flags more than 10 extra emails and malformed addresses inline and does not submit', async () => {
    const { vm } = await mountDialog()
    vm.form.name = '规则'
    vm.form.threshold.property = 'oilTemp'
    vm.form.threshold.value = '90'
    vm.form.emails = Array.from({ length: 11 }, (_, i) => `u${i}@example.com`).join('\n')
    await settle()
    expect(vm.emailError).toBe('另填邮箱最多 10 个')
    await vm.submit()
    expect(createAlarmRule).not.toHaveBeenCalled()

    vm.form.emails = 'ok@example.com, bad-address'
    await settle()
    expect(vm.emailError).toContain('bad-address')
    expect(document.body.textContent).toContain('邮箱格式不正确')
  })

  it('submits a threshold rule with a numeric value', async () => {
    const { wrapper, vm } = await mountDialog()
    vm.form.name = ' 绕组温度过高 '
    vm.form.threshold.property = 'oilTemp'
    vm.form.threshold.op = 'GT'
    vm.form.threshold.value = '90.5'
    vm.form.threshold.durationMinutes = 3
    vm.form.threshold.recoverMinutes = 2
    vm.form.emails = 'a@example.com\nb@example.com'
    await vm.submit()
    expect(createAlarmRule).toHaveBeenCalledWith({
      name: '绕组温度过高',
      type: 'THRESHOLD',
      severity: 'MAJOR',
      productKey: 'pk1',
      params: { property: 'oilTemp', op: 'GT', value: 90.5, durationMinutes: 3, recoverMinutes: 2 },
      extraEmails: ['a@example.com', 'b@example.com'],
      description: null,
    })
    expect(wrapper.emitted('saved')).toBeTruthy()
  })

  it('submits BOOL thresholds as booleans, offline and daily params in their own shape', async () => {
    const { vm } = await mountDialog()
    vm.form.name = 'r'
    vm.form.threshold.property = 'alarmFlag'
    vm.form.threshold.op = 'EQ'
    vm.form.threshold.value = 'true'
    await vm.submit()
    expect(vi.mocked(createAlarmRule).mock.calls[0][0].params).toMatchObject({ property: 'alarmFlag', op: 'EQ', value: true })

    vm.form.type = 'OFFLINE'
    vm.form.offline.offlineMinutes = 5
    await vm.submit()
    expect(vi.mocked(createAlarmRule).mock.calls[1][0]).toMatchObject({ type: 'OFFLINE', params: { offlineMinutes: 5 } })

    vm.form.type = 'DAILY'
    vm.form.daily = { property: 'count', method: 'DEVICE_TOTAL', direction: 'ABOVE', limit: 50 }
    await vm.submit()
    expect(vi.mocked(createAlarmRule).mock.calls[2][0]).toMatchObject({
      type: 'DAILY',
      params: { property: 'count', method: 'DEVICE_TOTAL', direction: 'ABOVE', limit: 50 },
    })
  })

  it('edits an existing rule with its own id and keeps the type fixed', async () => {
    const { vm } = await mountDialog(rule({ id: 9, name: '旧名称' }))
    expect(vm.form.name).toBe('旧名称')
    expect(vm.form.threshold.property).toBe('oilTemp')
    vm.form.name = '新名称'
    await vm.submit()
    expect(updateAlarmRule).toHaveBeenCalledWith(9, expect.objectContaining({ name: '新名称', type: 'THRESHOLD' }))
  })
})
