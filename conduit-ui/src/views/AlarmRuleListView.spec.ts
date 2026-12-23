/**
 * AlarmRuleListView 组件测试（V0.5-B spec 9）：启用开关调用 enable / disable、属性已不存在的行有提示、
 * 无 rule.manage 的身份隐藏写操作、空状态引导新建、活跃告警数链接到告警中心。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElSwitch } from 'element-plus'
import AlarmRuleListView from './AlarmRuleListView.vue'
import { deleteAlarmRule, disableAlarmRule, enableAlarmRule, listAlarmRules } from '@/api/alarmRules'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { rule, rulePage } from './alarmRuleTestData'
import { setLocale } from '@/i18n'

vi.mock('@/api/alarmRules', () => ({
  listAlarmRules: vi.fn(), createAlarmRule: vi.fn(), updateAlarmRule: vi.fn(),
  enableAlarmRule: vi.fn(), disableAlarmRule: vi.fn(), deleteAlarmRule: vi.fn(),
}))
vi.mock('@/api/thingModel', () => ({ thingModelApi: { list: vi.fn().mockResolvedValue([]) } }))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 100 }) } }))
vi.mock('@/api/organization', () => ({ projectApi: { list: vi.fn().mockResolvedValue([]) }, siteApi: { list: vi.fn().mockResolvedValue([]) } }))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') } }
})

async function mountView(user: Partial<UserView> = {}) {
  const router = createTestRouter()
  await router.push('/alarm-rules')
  await router.isReady()
  const wrapper = mount(AlarmRuleListView, {
    global: { plugins: [createTestPinia(user), router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, router }
}

describe('AlarmRuleListView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    document.body.innerHTML = ''
    vi.mocked(listAlarmRules).mockResolvedValue(rulePage([rule({ id: 1 }), rule({ id: 2, name: '已停用规则', enabled: false })]))
    vi.mocked(enableAlarmRule).mockResolvedValue(rule())
    vi.mocked(disableAlarmRule).mockResolvedValue(rule())
    vi.mocked(deleteAlarmRule).mockResolvedValue(undefined)
  })

  it('lists rules with 10 per page', async () => {
    await mountView()
    expect(listAlarmRules).toHaveBeenCalledWith(expect.objectContaining({ page: 1, size: 10 }))
  })

  it('calls disable for an enabled rule and enable for a disabled one', async () => {
    const { wrapper } = await mountView()
    const switches = wrapper.findAllComponents(ElSwitch)
    expect(switches).toHaveLength(2)
    switches[0].vm.$emit('change', false)
    await settle()
    expect(disableAlarmRule).toHaveBeenCalledWith(1)
    switches[1].vm.$emit('change', true)
    await settle()
    expect(enableAlarmRule).toHaveBeenCalledWith(2)
  })

  it('marks rules whose property no longer exists', async () => {
    vi.mocked(listAlarmRules).mockResolvedValue(rulePage([rule({ propertyMissing: true })]))
    const { wrapper } = await mountView()
    expect(wrapper.text()).toContain('属性已不存在')
  })

  it('hides write actions without rule.manage', async () => {
    const { wrapper } = await mountView({ role: 'TENANT_VIEWER' })
    expect(wrapper.findAllComponents(ElSwitch)).toHaveLength(0)
    expect(wrapper.find('[data-test="create-rule"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="edit-rule"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="delete-rule"]').exists()).toBe(false)
  })

  it('honours rule.manage from the fine-grained permissions', async () => {
    const { wrapper } = await mountView({ authorizationEnforced: true, permissions: ['alarm.read'], tenantPermissions: ['alarm.read', 'rule.manage'] })
    expect(wrapper.find('[data-test="create-rule"]').exists()).toBe(true)
  })

  it('uses the per-rule permissions in enforce mode', async () => {
    vi.mocked(listAlarmRules).mockResolvedValue(rulePage([rule({ id: 1, permissions: ['alarm.read'] }), rule({ id: 2, permissions: ['rule.manage'] })]))
    const { wrapper } = await mountView({ authorizationEnforced: true, permissions: ['rule.manage'], tenantPermissions: [] })
    expect(wrapper.findAllComponents(ElSwitch)).toHaveLength(1)
  })

  it('deletes after confirmation and reloads', async () => {
    const { wrapper } = await mountView()
    await wrapper.find('tr.el-table__row [data-test="delete-rule"]').trigger('click')
    await settle()
    expect(deleteAlarmRule).toHaveBeenCalledWith(1)
    expect(vi.mocked(listAlarmRules).mock.calls.length).toBeGreaterThanOrEqual(2)
  })

  it('shows an empty state with a create entry', async () => {
    vi.mocked(listAlarmRules).mockResolvedValue(rulePage([]))
    const { wrapper } = await mountView()
    expect(wrapper.text()).toContain('还没有告警规则')
    expect(wrapper.find('[data-test="empty-create"]').exists()).toBe(true)
  })
})

describe('AlarmRuleListView in English', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setLocale('en', { persist: false })
    document.body.innerHTML = ''
    vi.mocked(listAlarmRules).mockResolvedValue(rulePage([rule({ id: 1, scopeSiteCode: 'site-a' })]))
  })

  it('renders the page, table and summary in English', async () => {
    const { wrapper } = await mountView()
    const text = wrapper.text()
    for (const s of ['Alarm Rules', 'New rule', 'Threshold duration', 'Condition', 'Site site-a']) {
      expect(text).toContain(s)
    }
    expect(text).toMatch(/for \d+ min|triggers immediately/)
  })

  it('renders the rule dialog and validation in English, following a later language switch', async () => {
    const { wrapper } = await mountView()
    await wrapper.find('[data-test="create-rule"]').trigger('click')
    await settle()
    const dialog = () => document.body.querySelector('.el-dialog')!.textContent!
    expect(dialog()).toContain('New alarm rule')
    expect(dialog()).not.toMatch(/[\u4e00-\u9fff]/)
    wrapper.findComponent({ name: 'AlarmRuleDialog' }).vm.submit()
    await settle()
    expect(dialog()).toContain('Enter a rule name')
    setLocale('zh-CN', { persist: false })
    await settle()
    expect(dialog()).toContain('请输入规则名称')
  })
})
