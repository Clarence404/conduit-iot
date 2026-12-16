/** api/alarms 请求形状测试（V0.6-B spec 3.2～3.5、3.7）：指派、关闭、重新打开、评论、候选人、我的待处理计数与 assignee 筛选。 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { http } from './client'
import {
  alarmCandidates,
  assignAlarms,
  closeAlarms,
  commentAlarm,
  listAlarms,
  myAlarmCount,
  reopenAlarms,
  tenantAlarmAssignees,
} from './alarms'

vi.mock('./client', () => ({ http: { get: vi.fn(), post: vi.fn() } }))

describe('api/alarms', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(http.get).mockResolvedValue({ data: 'G' })
    vi.mocked(http.post).mockResolvedValue({ data: 'P' })
  })

  it('posts assign / close / reopen bodies', async () => {
    expect(await assignAlarms([1, 2], 'ops', '请处理')).toBe('P')
    expect(http.post).toHaveBeenLastCalledWith('/api/v1/alarms/assign', { ids: [1, 2], assignee: 'ops', note: '请处理' })
    await assignAlarms([1], null)
    expect(http.post).toHaveBeenLastCalledWith('/api/v1/alarms/assign', { ids: [1], assignee: null })
    // 空白备注不带 note 字段
    await assignAlarms([1], 'ops', '  ')
    expect(http.post).toHaveBeenLastCalledWith('/api/v1/alarms/assign', { ids: [1], assignee: 'ops' })
    await closeAlarms([3], '误报')
    expect(http.post).toHaveBeenLastCalledWith('/api/v1/alarms/close', { ids: [3], note: '误报' })
    await reopenAlarms([3], '复查')
    expect(http.post).toHaveBeenLastCalledWith('/api/v1/alarms/reopen', { ids: [3], note: '复查' })
  })

  it('posts a comment to the alarm', async () => {
    await commentAlarm(5, '已到现场')
    expect(http.post).toHaveBeenLastCalledWith('/api/v1/alarms/5/comments', { text: '已到现场' })
  })

  it('reads candidates, tenant assignees and my count', async () => {
    await alarmCandidates(5, '王')
    expect(http.get).toHaveBeenLastCalledWith('/api/v1/alarms/5/assignees', { params: { keyword: '王' } })
    await alarmCandidates(5)
    expect(http.get).toHaveBeenLastCalledWith('/api/v1/alarms/5/assignees', { params: {} })
    await tenantAlarmAssignees('li')
    expect(http.get).toHaveBeenLastCalledWith('/api/v1/alarms/assignees', { params: { keyword: 'li' } })
    vi.mocked(http.get).mockResolvedValue({ data: { count: 4 } })
    expect(await myAlarmCount()).toBe(4)
    expect(http.get).toHaveBeenLastCalledWith('/api/v1/alarms/mine/count')
  })

  it('passes the assignee filter to the list', async () => {
    await listAlarms({ assignee: 'me', state: 'ALL' })
    expect(http.get).toHaveBeenLastCalledWith('/api/v1/alarms', { params: { assignee: 'me', state: 'ALL' } })
  })
})
