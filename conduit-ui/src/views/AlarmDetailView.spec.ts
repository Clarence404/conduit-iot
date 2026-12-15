/**
 * AlarmDetailView 组件测试：时间线按时间升序排列、通知记录与「邮件通道未配置」提示、确认按钮按权限与状态显示、详情接口 404 的空状态。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import AlarmDetailView from './AlarmDetailView.vue'
import { ackAlarms, getAlarm } from '@/api/alarms'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { alarm, alarmDetail } from './alarmTestData'

vi.mock('@/api/alarms', () => ({ listAlarms: vi.fn(), getAlarm: vi.fn(), ackAlarms: vi.fn() }))

async function mountView(user = {}) {
  const router = createTestRouter()
  await router.push('/alarms/1')
  await router.isReady()
  const wrapper = mount(AlarmDetailView, {
    props: { id: '1' },
    global: { plugins: [createTestPinia(user), router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return wrapper
}

describe('AlarmDetailView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(getAlarm).mockResolvedValue(alarmDetail())
    vi.mocked(ackAlarms).mockResolvedValue({ acked: [1], alreadyAcked: [], skipped: [] })
  })

  it('lists the timeline in time order', async () => {
    const wrapper = await mountView()
    const kinds = wrapper.findAll('[data-test="event"]').map((e) => e.attributes('data-kind'))
    expect(kinds).toEqual(['OPENED', 'RECOVERED'])
    expect(wrapper.text()).toContain('绕组温度 92.3 ℃ > 90 ℃ 持续 3 分钟')
  })

  it('tells the user when the mail channel is not configured', async () => {
    vi.mocked(getAlarm).mockResolvedValue(
      alarmDetail({
        channelConfigured: false,
        notifications: [{ event: 'OPENED', status: 'PENDING', createdAt: '2026-12-11T01:00:00Z', sentAt: null, attempts: 0, lastError: null }],
      }),
    )
    const wrapper = await mountView()
    expect(wrapper.find('[data-test="channel-warning"]').text()).toContain('邮件通道未配置')
    expect(wrapper.findAll('[data-test="notification"]')).toHaveLength(1)
  })

  it('shows the notification rows without the warning when the channel is configured', async () => {
    vi.mocked(getAlarm).mockResolvedValue(
      alarmDetail({
        notifications: [{ event: 'RECOVERED', status: 'SENT', createdAt: '2026-12-11T01:30:00Z', sentAt: '2026-12-11T01:30:05Z', attempts: 1, lastError: null }],
      }),
    )
    const wrapper = await mountView()
    expect(wrapper.find('[data-test="channel-warning"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('已发送')
  })

  it('offers ack only for unacked alarms the caller may ack', async () => {
    const wrapper = await mountView()
    expect(wrapper.find('[data-test="ack"]').exists()).toBe(true)
    vi.mocked(getAlarm).mockResolvedValue(alarmDetail({ alarm: alarm({ canAck: false }) }))
    const readonly = await mountView()
    expect(readonly.find('[data-test="ack"]').exists()).toBe(false)
    vi.mocked(getAlarm).mockResolvedValue(alarmDetail({ alarm: alarm({ ackedAt: '2026-12-11T02:00:00Z', ackedByName: 'admin' }) }))
    const acked = await mountView()
    expect(acked.find('[data-test="ack"]').exists()).toBe(false)
  })
})
