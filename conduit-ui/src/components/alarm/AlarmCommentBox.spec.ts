/**
 * AlarmCommentBox 组件测试（V0.6-B spec 3.3、3.7）：1000 码点以内（超过禁止提交）、空白禁止提交、Ctrl+Enter 提交、
 * 成功后清空并发出 commented、TOO_MANY_COMMENTS 显示后端 detail 且保留正文。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import { AxiosError } from 'axios'
import AlarmCommentBox from './AlarmCommentBox.vue'
import { commentAlarm } from '@/api/alarms'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/alarms', () => ({ commentAlarm: vi.fn() }))

function mountBox() {
  return mount(AlarmCommentBox, { props: { alarmId: 7 }, global: { plugins: [ElementPlus] }, attachTo: document.body })
}

async function type(w: ReturnType<typeof mountBox>, text: string) {
  await w.find('textarea').setValue(text)
  await settle()
}

describe('AlarmCommentBox', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(commentAlarm).mockResolvedValue({ kind: 'COMMENT', at: '2026-12-16T01:00:00Z', value: null, message: null, actorName: 'admin', note: '已到现场' })
  })
  afterEach(() => {
    vi.restoreAllMocks()
    document.body.innerHTML = ''
  })

  it('blocks empty and over-long comments', async () => {
    const w = mountBox()
    const button = () => w.find('[data-test="comment-submit"]')
    expect(button().attributes('disabled')).toBeDefined()
    await type(w, '   ')
    expect(button().attributes('disabled')).toBeDefined()
    await type(w, 'a'.repeat(1001))
    expect(button().attributes('disabled')).toBeDefined()
    expect(w.text()).toContain('1001 / 1000')
    await w.find('textarea').trigger('keydown', { key: 'Enter', ctrlKey: true })
    await settle()
    expect(commentAlarm).not.toHaveBeenCalled()
    await type(w, '😀'.repeat(1000))
    expect(button().attributes('disabled')).toBeUndefined()
  })

  it('submits with Ctrl+Enter, clears the box and emits commented', async () => {
    const w = mountBox()
    await type(w, ' 已到现场 ')
    await w.find('textarea').trigger('keydown', { key: 'Enter', ctrlKey: true })
    await settle()
    expect(commentAlarm).toHaveBeenCalledWith(7, '已到现场')
    expect(w.emitted('commented')).toHaveLength(1)
    expect((w.find('textarea').element as HTMLTextAreaElement).value).toBe('')
  })

  it('does not submit on a plain Enter', async () => {
    const w = mountBox()
    await type(w, '换行')
    await w.find('textarea').trigger('keydown', { key: 'Enter' })
    await settle()
    expect(commentAlarm).not.toHaveBeenCalled()
  })

  it('keeps the text and shows the backend detail of TOO_MANY_COMMENTS', async () => {
    const error = vi.spyOn(ElMessage, 'error')
    vi.mocked(commentAlarm).mockRejectedValue(
      new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
        status: 409, data: { code: 'TOO_MANY_COMMENTS', detail: '每条告警最多 500 条评论' }, statusText: '', headers: {}, config: {} as never,
      } as never),
    )
    const w = mountBox()
    await type(w, '再补充一句')
    await w.find('[data-test="comment-submit"]').trigger('click')
    await settle()
    expect(error).toHaveBeenCalledWith('每条告警最多 500 条评论')
    expect((w.find('textarea').element as HTMLTextAreaElement).value).toBe('再补充一句')
  })
})
