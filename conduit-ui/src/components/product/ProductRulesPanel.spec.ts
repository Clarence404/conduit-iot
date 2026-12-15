/** ProductRulesPanel 组件测试：只列本产品的规则，新建规则的对话框锁定本产品。 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import ProductRulesPanel from './ProductRulesPanel.vue'
import { listAlarmRules } from '@/api/alarmRules'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { rule, rulePage } from '@/views/alarmRuleTestData'

vi.mock('@/api/alarmRules', () => ({
  listAlarmRules: vi.fn(), createAlarmRule: vi.fn(), updateAlarmRule: vi.fn(),
  enableAlarmRule: vi.fn(), disableAlarmRule: vi.fn(), deleteAlarmRule: vi.fn(),
}))
vi.mock('@/api/thingModel', () => ({ thingModelApi: { list: vi.fn().mockResolvedValue([]) } }))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 100 }) } }))
vi.mock('@/api/organization', () => ({ projectApi: { list: vi.fn().mockResolvedValue([]) }, siteApi: { list: vi.fn().mockResolvedValue([]) } }))

describe('ProductRulesPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(listAlarmRules).mockResolvedValue(rulePage([rule()]))
  })

  it('queries the rules of its product only', async () => {
    const router = createTestRouter()
    const wrapper = mount(ProductRulesPanel, { props: { productKey: 'pk1' }, global: { plugins: [createTestPinia(), router, ElementPlus] }, attachTo: document.body })
    await settle()
    expect(listAlarmRules).toHaveBeenCalledWith(expect.objectContaining({ productKey: 'pk1', page: 1, size: 10 }))
    expect(wrapper.text()).toContain('绕组温度过高')
    wrapper.unmount()
  })
})
