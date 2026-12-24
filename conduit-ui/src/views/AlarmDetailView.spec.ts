/**
 * AlarmDetailView 组件测试：时间线按时间升序排列、通知记录与「邮件通道未配置」提示、确认按钮按权限与状态显示、详情接口 404 的空状态。
 * V0.6-B：canAck 为假或只读身份时没有指派 / 关闭 / 重新打开 / 评论框；重新打开只在已关闭时出现、关闭只在未关闭时出现；
 * 关闭确认框说明「条件仍满足时，需先恢复正常才会再次告警」；时间线四种新事件的中文与图标；指派人、手工关闭的显示；评论后刷新。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import AlarmDetailView from './AlarmDetailView.vue'
import { ackAlarms, alarmCandidates, commentAlarm, getAlarm } from '@/api/alarms'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'
import { alarm, alarmDetail } from './alarmTestData'

vi.mock('@/api/alarms', () => ({
  listAlarms: vi.fn(),
  getAlarm: vi.fn(),
  ackAlarms: vi.fn(),
  assignAlarms: vi.fn(),
  closeAlarms: vi.fn(),
  reopenAlarms: vi.fn(),
  commentAlarm: vi.fn(),
  alarmCandidates: vi.fn(),
  tenantAlarmAssignees: vi.fn(),
}))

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
    vi.mocked(alarmCandidates).mockResolvedValue([{ username: 'ops', displayName: '运维小王' }])
    vi.mocked(commentAlarm).mockResolvedValue({ kind: 'COMMENT', at: '2026-12-16T01:00:00Z', value: null, message: null, actorName: 'admin', note: 'x' })
    document.body.innerHTML = ''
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

  it('hides every handling action and the comment box when canAck is false', async () => {
    vi.mocked(getAlarm).mockResolvedValue(alarmDetail({ alarm: alarm({ canAck: false }) }))
    const wrapper = await mountView()
    for (const t of ['assign', 'close', 'reopen', 'comment-box']) {
      expect(wrapper.find(`[data-test="${t}"]`).exists()).toBe(false)
    }
  })

  it('hides handling for read-only users', async () => {
    const wrapper = await mountView({ role: 'TENANT_VIEWER', authorizationEnforced: true, permissions: ['alarm.read'], tenantPermissions: [] })
    for (const t of ['assign', 'close', 'reopen', 'comment-box']) {
      expect(wrapper.find(`[data-test="${t}"]`).exists()).toBe(false)
    }
  })

  it('offers assign, close and the comment box on an open alarm but not reopen', async () => {
    const wrapper = await mountView()
    expect(wrapper.find('[data-test="assign"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="close"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="reopen"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="comment-box"]').exists()).toBe(true)
  })

  it('offers reopen only on a closed alarm', async () => {
    vi.mocked(getAlarm).mockResolvedValue(
      alarmDetail({
        alarm: alarm({ state: 'CLOSED', status: 'RECOVERED', recoverReason: 'MANUAL', closedAt: '2026-12-11T03:00:00Z', closedByName: '管理员', ackedAt: '2026-12-11T03:00:00Z' }),
      }),
    )
    const wrapper = await mountView()
    expect(wrapper.find('[data-test="reopen"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="close"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="assign"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="comment-box"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('手工关闭')
    expect(wrapper.text()).toContain('管理员')
    // 头部状态标签也带「手工关闭」
    expect(wrapper.find('[data-test="manual-tag"]').exists()).toBe(true)
  })

  it('explains the close semantics in the close dialog', async () => {
    const wrapper = await mountView()
    await wrapper.find('[data-test="close"]').trigger('click')
    await settle()
    expect((document.body.querySelector('.handle-dialog') as HTMLElement).textContent).toContain('条件仍满足时，需先恢复正常才会再次告警')
  })

  it('opens the assign dialog with candidates of this alarm', async () => {
    const wrapper = await mountView()
    await wrapper.find('[data-test="assign"]').trigger('click')
    await settle()
    expect(alarmCandidates).toHaveBeenCalledWith(1, undefined)
  })

  it('shows the assignee', async () => {
    vi.mocked(getAlarm).mockResolvedValue(alarmDetail({ alarm: alarm({ assignee: { username: 'ops', displayName: '运维小王' }, assignedAt: '2026-12-11T02:00:00Z' }) }))
    const wrapper = await mountView()
    expect(wrapper.find('[data-test="assignee"]').text()).toContain('运维小王（ops）')
  })

  it('labels the new timeline events in Chinese with icons and shows comments as plain text', async () => {
    vi.mocked(getAlarm).mockResolvedValue(
      alarmDetail({
        events: [
          { kind: 'OPENED', at: '2026-12-11T01:00:00Z', value: '92.3', message: '开启', actorName: null, note: null },
          { kind: 'ASSIGNED', at: '2026-12-11T01:10:00Z', value: 'ops', message: null, actorName: 'admin', note: '请处理' },
          { kind: 'COMMENT', at: '2026-12-11T01:20:00Z', value: null, message: null, actorName: 'ops', note: '<b>已到现场</b>' },
          { kind: 'UNASSIGNED', at: '2026-12-11T01:30:00Z', value: 'ops', message: null, actorName: 'admin', note: null },
          { kind: 'REOPENED', at: '2026-12-11T01:40:00Z', value: null, message: null, actorName: 'admin', note: '复查' },
        ],
      }),
    )
    const wrapper = await mountView()
    const items = wrapper.findAll('[data-test="event"]')
    expect(items.map((e) => e.attributes('data-kind'))).toEqual(['OPENED', 'ASSIGNED', 'COMMENT', 'UNASSIGNED', 'REOPENED'])
    expect(items[1].text()).toContain('已指派')
    expect(items[1].text()).toContain('指派给 ops')
    expect(items[2].text()).toContain('评论')
    expect(items[2].find('[data-test="comment-text"]').text()).toBe('<b>已到现场</b>')
    expect(items[2].find('b').exists()).toBe(false)
    expect(items[3].text()).toContain('取消指派')
    expect(items[4].text()).toContain('重新打开')
    for (const i of [1, 2, 3, 4]) {
      expect(items[i].find('.el-timeline-item__icon').exists()).toBe(true)
    }
  })

  it('reloads after a comment is posted', async () => {
    const wrapper = await mountView()
    const before = vi.mocked(getAlarm).mock.calls.length
    await wrapper.find('[data-test="comment-box"] textarea').setValue('已到现场')
    await wrapper.find('[data-test="comment-submit"]').trigger('click')
    await settle()
    expect(commentAlarm).toHaveBeenCalledWith(1, '已到现场')
    expect(vi.mocked(getAlarm).mock.calls.length).toBeGreaterThan(before)
  })
})

describe('AlarmDetailView in English', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setLocale('en', { persist: false })
    vi.mocked(getAlarm).mockResolvedValue(
      alarmDetail({
        events: [
          { kind: 'OPENED', at: '2026-12-11T01:00:00Z', value: '92.3', message: null, actorName: null, note: null },
          { kind: 'NOTE', at: '2026-12-11T01:10:00Z', value: null, message: '重复开启已忽略', actorName: null, note: null },
          { kind: 'ASSIGNED', at: '2026-12-11T01:20:00Z', value: 'ops', message: null, actorName: 'admin', note: '手工关闭' },
        ],
        notifications: [{ event: 'OPENED', status: 'PENDING', createdAt: '2026-12-11T01:00:00Z', sentAt: null, attempts: 0, lastError: null }],
        channelConfigured: false,
      }),
    )
    vi.mocked(alarmCandidates).mockResolvedValue([])
    document.body.innerHTML = ''
  })

  it('renders headings, timeline kinds and notifications in English', async () => {
    const wrapper = await mountView()
    const text = wrapper.text()
    for (const s of ['Acknowledge alarm', 'Timeline', 'Alarm opened', 'System note', 'Assigned', 'Assigned to ops', 'Notifications', 'Opened notification', 'Pending', 'Email channel is not configured', 'Not recovered yet', 'Post comment']) {
      expect(text).toContain(s)
    }
  })

  it('shows server-stored notes as they are', async () => {
    const wrapper = await mountView()
    expect(wrapper.text()).toContain('重复开启已忽略')
    expect(wrapper.text()).toContain('Note: 手工关闭')
  })
})
