/**
 * AlarmAssignDialog 组件测试（V0.6-B spec 3.2、3.7）：单条用该告警的候选人、批量用租户级候选人且远程搜索约 300 毫秒去抖；
 * 选人或「取消指派」后提交 assignAlarms，结果提示「成功 N 条，跳过 M 条」与原因中文；ASSIGNEE_NOT_FOUND 显示后端 detail。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElSelect } from 'element-plus'
import { AxiosError } from 'axios'
import AlarmAssignDialog from './AlarmAssignDialog.vue'
import { alarmCandidates, assignAlarms, tenantAlarmAssignees } from '@/api/alarms'
import { settle } from '@/test/viewTestUtils'
import { refreshMyAlarmCount } from '@/composables/useMyAlarmCount'

vi.mock('@/api/alarms', () => ({
  alarmCandidates: vi.fn(),
  tenantAlarmAssignees: vi.fn(),
  assignAlarms: vi.fn(),
}))
vi.mock('@/composables/useMyAlarmCount', () => ({ refreshMyAlarmCount: vi.fn() }))

const USERS = [
  { username: 'ops', displayName: '运维小王' },
  { username: 'li', displayName: null },
]

function mountDialog(ids: number[]) {
  return mount(AlarmAssignDialog, {
    props: { modelValue: true, ids },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
}

function submit() {
  ;(document.body.querySelector('[data-test="assign-submit"]') as HTMLButtonElement).click()
}

describe('AlarmAssignDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(alarmCandidates).mockResolvedValue(USERS)
    vi.mocked(tenantAlarmAssignees).mockResolvedValue(USERS)
    vi.mocked(assignAlarms).mockResolvedValue({ changed: [1], unchanged: [], skipped: [] })
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
    document.body.innerHTML = ''
  })

  it('loads candidates of the single alarm and assigns the chosen user with a note', async () => {
    const success = vi.spyOn(ElMessage, 'success')
    const w = mountDialog([1])
    await settle()
    expect(alarmCandidates).toHaveBeenCalledWith(1, undefined)
    expect(tenantAlarmAssignees).not.toHaveBeenCalled()
    w.findComponent(ElSelect).vm.$emit('update:modelValue', 'ops')
    const textarea = document.body.querySelector('.assign-dialog textarea') as HTMLTextAreaElement
    textarea.value = '请尽快处理'
    textarea.dispatchEvent(new Event('input'))
    await settle()
    submit()
    await settle()
    expect(assignAlarms).toHaveBeenCalledWith([1], 'ops', '请尽快处理')
    expect(success).toHaveBeenCalledWith('成功 1 条，跳过 0 条')
    expect(w.emitted('done')).toHaveLength(1)
    expect(w.emitted('update:modelValue')?.at(-1)).toEqual([false])
  })

  it('unassigns with null', async () => {
    const w = mountDialog([1])
    await settle()
    w.findComponent(ElSelect).vm.$emit('update:modelValue', '__none__')
    await settle()
    submit()
    await settle()
    expect(assignAlarms).toHaveBeenCalledWith([1], null, '')
  })

  it('does not submit before a choice is made', async () => {
    mountDialog([1])
    await settle()
    expect((document.body.querySelector('[data-test="assign-submit"]') as HTMLButtonElement).disabled).toBe(true)
  })

  it('searches tenant assignees with a 300 ms debounce in batch mode', async () => {
    vi.useFakeTimers()
    const w = mountDialog([1, 2])
    await vi.advanceTimersByTimeAsync(0)
    expect(alarmCandidates).not.toHaveBeenCalled()
    expect(tenantAlarmAssignees).toHaveBeenCalledTimes(1)
    const remote = w.findComponent(ElSelect).props('remoteMethod') as (q: string) => void
    remote('运')
    remote('运维')
    await vi.advanceTimersByTimeAsync(200)
    expect(tenantAlarmAssignees).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(150)
    expect(tenantAlarmAssignees).toHaveBeenCalledTimes(2)
    expect(tenantAlarmAssignees).toHaveBeenLastCalledWith('运维')
  })

  it('re-fetches all candidates when the dropdown opens after a keyword search', async () => {
    vi.useFakeTimers()
    const w = mountDialog([1, 2])
    await vi.advanceTimersByTimeAsync(0)
    const select = w.findComponent(ElSelect)
    ;(select.props('remoteMethod') as (q: string) => void)('运维')
    await vi.advanceTimersByTimeAsync(350)
    expect(tenantAlarmAssignees).toHaveBeenLastCalledWith('运维')
    select.vm.$emit('visible-change', true)
    await vi.advanceTimersByTimeAsync(0)
    expect(tenantAlarmAssignees).toHaveBeenLastCalledWith(undefined)
    expect(tenantAlarmAssignees).toHaveBeenCalledTimes(3)
    // 没搜过关键字时展开不重复请求
    select.vm.$emit('visible-change', true)
    await vi.advanceTimersByTimeAsync(0)
    expect(tenantAlarmAssignees).toHaveBeenCalledTimes(3)
  })

  it('refreshes the my-alarm badge after a successful assign', async () => {
    const w = mountDialog([1])
    await settle()
    w.findComponent(ElSelect).vm.$emit('update:modelValue', 'ops')
    await settle()
    submit()
    await settle()
    expect(refreshMyAlarmCount).toHaveBeenCalledTimes(1)
  })

  it('reports skipped reasons in Chinese', async () => {
    const warning = vi.spyOn(ElMessage, 'warning')
    vi.mocked(assignAlarms).mockResolvedValue({ changed: [], unchanged: [], skipped: [{ id: 2, reason: 'ASSIGNEE_NO_ACCESS' }] })
    const w = mountDialog([2])
    await settle()
    w.findComponent(ElSelect).vm.$emit('update:modelValue', 'li')
    await settle()
    submit()
    await settle()
    expect(warning).toHaveBeenCalledWith('成功 0 条，跳过 1 条（被指派人对该设备无权限 1 条）')
  })

  it('shows the backend detail of ASSIGNEE_NOT_FOUND and keeps the dialog open', async () => {
    const error = vi.spyOn(ElMessage, 'error')
    vi.mocked(assignAlarms).mockRejectedValue(
      new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
        status: 400, data: { code: 'ASSIGNEE_NOT_FOUND', detail: '指派的用户不存在或已停用' }, statusText: '', headers: {}, config: {} as never,
      } as never),
    )
    const w = mountDialog([1])
    await settle()
    w.findComponent(ElSelect).vm.$emit('update:modelValue', 'ghost')
    await settle()
    submit()
    await settle()
    expect(error).toHaveBeenCalledWith('指派的用户不存在或已停用')
    expect(refreshMyAlarmCount).not.toHaveBeenCalled()
    expect(w.emitted('done')).toBeUndefined()
  })
})
