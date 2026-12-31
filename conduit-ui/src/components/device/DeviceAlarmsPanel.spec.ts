/**
 * DeviceAlarmsPanel 组件测试：只查询该设备的告警（含已关闭），可见时每 10 秒刷新，空状态说明，详情链接，
 * 手工关闭列只看「已关闭且有手工关闭人」（V0.6-B）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import DeviceAlarmsPanel from './DeviceAlarmsPanel.vue'
import { listAlarms } from '@/api/alarms'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { alarm, alarmPage } from '@/views/alarmTestData'

vi.mock('@/api/alarms', () => ({ listAlarms: vi.fn(), getAlarm: vi.fn(), ackAlarms: vi.fn() }))

async function mountPanel() {
  const router = createTestRouter()
  await router.push('/devices/dk1')
  await router.isReady()
  const wrapper = mount(DeviceAlarmsPanel, {
    props: { deviceKey: 'dk1' },
    global: { plugins: [createTestPinia(), router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, router }
}

describe('DeviceAlarmsPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(listAlarms).mockResolvedValue(alarmPage([alarm()]))
  })

  it('queries only this device', async () => {
    await mountPanel()
    expect(listAlarms).toHaveBeenCalledWith(expect.objectContaining({ deviceKey: 'dk1', page: 1, size: 10 }))
    for (const [q] of vi.mocked(listAlarms).mock.calls) expect(q?.deviceKey).toBe('dk1')
  })

  it('renders the alarm row with severity and state tags', async () => {
    const { wrapper } = await mountPanel()
    expect(wrapper.text()).toContain('绕组温度过高')
    expect(wrapper.text()).toContain('紧急')
    expect(wrapper.text()).toContain('活跃')
  })

  it('shows an empty state when the device has no alarms', async () => {
    vi.mocked(listAlarms).mockResolvedValue(alarmPage([]))
    const { wrapper } = await mountPanel()
    expect(wrapper.text()).toContain('该设备还没有告警记录')
  })

  it('tags manually closed alarms and not reopened ones', async () => {
    vi.mocked(listAlarms).mockResolvedValue(
      alarmPage([
        alarm({ id: 1, state: 'CLOSED', status: 'RECOVERED', recoverReason: '已恢复', closedByName: '管理员' }),
        alarm({ id: 2, state: 'UNACKED', status: 'RECOVERED', recoverReason: 'MANUAL', closedByName: null }),
      ]),
    )
    const { wrapper } = await mountPanel()
    expect(wrapper.findAll('[data-test="manual-cell"]').map((c) => c.text())).toEqual(['是', '—'])
  })

  it('links to the alarm detail', async () => {
    const { wrapper, router } = await mountPanel()
    await wrapper.find('[data-test="detail"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.name).toBe('alarm-detail')
  })
})
