/** AlarmSeverityTag / AlarmStateTag / AckDialog 组件测试：级别与状态的中文与颜色类型、手工关闭标签（V0.6-B）、确认对话框提交与结果提示。 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import AlarmSeverityTag from './AlarmSeverityTag.vue'
import AlarmStateTag from './AlarmStateTag.vue'
import AckDialog from './AckDialog.vue'
import { ackAlarms } from '@/api/alarms'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/alarms', () => ({ listAlarms: vi.fn(), getAlarm: vi.fn(), ackAlarms: vi.fn() }))

describe('alarm tags', () => {
  it('maps severity to Chinese labels and tag types', () => {
    const cases = [['CRITICAL', '紧急', 'danger'], ['MAJOR', '重要', 'warning'], ['MINOR', '次要', 'info']] as const
    for (const [severity, label, type] of cases) {
      const w = mount(AlarmSeverityTag, { props: { severity }, global: { plugins: [ElementPlus] } })
      expect(w.text()).toBe(label)
      expect(w.classes()).toContain(`el-tag--${type}`)
    }
  })

  it('maps state to Chinese labels', () => {
    const cases = [['ACTIVE', '活跃', 'danger'], ['UNACKED', '待确认', 'warning'], ['CLOSED', '已关闭', 'info']] as const
    for (const [state, label, type] of cases) {
      const w = mount(AlarmStateTag, { props: { state }, global: { plugins: [ElementPlus] } })
      expect(w.text()).toBe(label)
      expect(w.classes()).toContain(`el-tag--${type}`)
    }
  })

  it('adds a 手工关闭 tag for manually closed alarms (V0.6-B)', () => {
    const manual = mount(AlarmStateTag, { props: { state: 'CLOSED', closedByName: '管理员' }, global: { plugins: [ElementPlus] } })
    expect(manual.find('[data-test="manual-tag"]').text()).toBe('手工关闭')
    expect(manual.find('[data-test="state-tag"]').text()).toBe('已关闭')
    const auto = mount(AlarmStateTag, { props: { state: 'CLOSED', closedByName: null }, global: { plugins: [ElementPlus] } })
    expect(auto.find('[data-test="manual-tag"]').exists()).toBe(false)
  })

  it('drops the 手工关闭 tag once the alarm is reopened', () => {
    // 重新打开后状态回到待确认、closedByName 清空（recoverReason 仍为 MANUAL 也不显示）
    const reopened = mount(AlarmStateTag, { props: { state: 'UNACKED', closedByName: null }, global: { plugins: [ElementPlus] } })
    expect(reopened.find('[data-test="manual-tag"]').exists()).toBe(false)
    const stale = mount(AlarmStateTag, { props: { state: 'UNACKED', closedByName: '管理员' }, global: { plugins: [ElementPlus] } })
    expect(stale.find('[data-test="manual-tag"]').exists()).toBe(false)
  })
})

describe('AckDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    document.body.innerHTML = ''
  })

  it('submits the ids with the note and emits acked', async () => {
    vi.mocked(ackAlarms).mockResolvedValue({ acked: [3], alreadyAcked: [], skipped: [] })
    const w = mount(AckDialog, { props: { modelValue: true, ids: [3] }, global: { plugins: [ElementPlus] }, attachTo: document.body })
    await settle()
    ;(document.body.querySelector('[data-test="ack-submit"]') as HTMLElement).click()
    await settle()
    expect(ackAlarms).toHaveBeenCalledWith([3], '')
    expect(w.emitted('acked')).toHaveLength(1)
    expect(w.emitted('update:modelValue')?.at(-1)).toEqual([false])
  })
})
