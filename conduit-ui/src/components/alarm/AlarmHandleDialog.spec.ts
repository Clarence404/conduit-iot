/**
 * AlarmHandleDialog 组件测试（V0.6-B spec 3.4、3.7）：关闭与重新打开共用，备注必填；关闭说明含
 * 「条件仍满足时，需先恢复正常才会再次告警」；提交后按结果提示并发出 done；TOO_MANY_IDS 显示后端 detail。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import { AxiosError } from 'axios'
import AlarmHandleDialog from './AlarmHandleDialog.vue'
import { closeAlarms, reopenAlarms } from '@/api/alarms'
import { settle } from '@/test/viewTestUtils'
import { refreshMyAlarmCount } from '@/composables/useMyAlarmCount'

vi.mock('@/api/alarms', () => ({ closeAlarms: vi.fn(), reopenAlarms: vi.fn() }))
vi.mock('@/composables/useMyAlarmCount', () => ({ refreshMyAlarmCount: vi.fn() }))

function mountDialog(mode: 'close' | 'reopen', ids = [1]) {
  return mount(AlarmHandleDialog, {
    props: { modelValue: true, ids, mode },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
}

async function typeNote(text: string) {
  const textarea = document.body.querySelector('.handle-dialog textarea') as HTMLTextAreaElement
  textarea.value = text
  textarea.dispatchEvent(new Event('input'))
  await settle()
}

function submitButton() {
  return document.body.querySelector('[data-test="handle-submit"]') as HTMLButtonElement
}

describe('AlarmHandleDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(closeAlarms).mockResolvedValue({ changed: [1], unchanged: [], skipped: [] })
    vi.mocked(reopenAlarms).mockResolvedValue({ changed: [1], unchanged: [], skipped: [] })
  })
  afterEach(() => {
    vi.restoreAllMocks()
    document.body.innerHTML = ''
  })

  it('explains the close semantics and requires a note', async () => {
    mountDialog('close')
    await settle()
    const dialog = document.body.querySelector('.handle-dialog') as HTMLElement
    expect(dialog.textContent).toContain('关闭告警')
    expect(dialog.textContent).toContain('条件仍满足时，需先恢复正常才会再次告警')
    expect(submitButton().disabled).toBe(true)
    await typeNote('   ')
    expect(submitButton().disabled).toBe(true)
  })

  it('closes with the trimmed note and reports the result', async () => {
    const success = vi.spyOn(ElMessage, 'success')
    const w = mountDialog('close', [1, 2])
    await settle()
    vi.mocked(closeAlarms).mockResolvedValue({ changed: [1], unchanged: [], skipped: [{ id: 2, reason: 'CLOSED' }] })
    await typeNote(' 误报 ')
    submitButton().click()
    await settle()
    expect(closeAlarms).toHaveBeenCalledWith([1, 2], '误报')
    expect(refreshMyAlarmCount).toHaveBeenCalledTimes(1)
    expect(success).toHaveBeenCalledWith('成功 1 条，跳过 1 条（已关闭 1 条）')
    expect(w.emitted('done')).toHaveLength(1)
  })

  it('reopens closed alarms', async () => {
    const w = mountDialog('reopen')
    await settle()
    expect((document.body.querySelector('.handle-dialog') as HTMLElement).textContent).toContain('重新打开告警')
    await typeNote('需要复查')
    submitButton().click()
    await settle()
    expect(reopenAlarms).toHaveBeenCalledWith([1], '需要复查')
    expect(w.emitted('done')).toHaveLength(1)
    expect(refreshMyAlarmCount).toHaveBeenCalledTimes(1)
  })

  it('shows the backend detail of TOO_MANY_IDS', async () => {
    const error = vi.spyOn(ElMessage, 'error')
    vi.mocked(closeAlarms).mockRejectedValue(
      new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
        status: 400, data: { code: 'TOO_MANY_IDS', detail: '一次最多关闭 100 条告警' }, statusText: '', headers: {}, config: {} as never,
      } as never),
    )
    const w = mountDialog('close')
    await settle()
    await typeNote('误报')
    submitButton().click()
    await settle()
    expect(error).toHaveBeenCalledWith('一次最多关闭 100 条告警')
    expect(refreshMyAlarmCount).not.toHaveBeenCalled()
    expect(w.emitted('done')).toBeUndefined()
  })
})
