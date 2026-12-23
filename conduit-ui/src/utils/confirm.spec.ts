/** confirmAction 测试：编程式确认框不在 el-config-provider 之内，按钮文字须由封装按当前语言补齐（Review Focus 4） */
import { describe, expect, it } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { setLocale } from '@/i18n'
import { confirmAction } from './confirm'

/** 等确认框渲染后读出按钮文字，再点「取消」关闭 */
async function buttonsOf(p: Promise<void>): Promise<string[]> {
  p.catch(() => undefined)
  await flushPromises()
  await new Promise((r) => setTimeout(r, 0))
  const buttons = [...document.body.querySelectorAll<HTMLButtonElement>('.el-message-box__btns button')]
  const texts = buttons.map((b) => b.textContent?.trim() ?? '')
  buttons[0]?.click()
  await flushPromises()
  return texts
}

describe('confirmAction', () => {
  it('confirmActionButtonsInEnglish', async () => {
    setLocale('en', { persist: false })
    const texts = await buttonsOf(confirmAction('Delete it?', 'Delete'))
    expect(texts).toEqual(['Cancel', 'OK'])
    document.body.innerHTML = ''
  })

  it('uses Chinese buttons in the Chinese UI and lets callers override the confirm text', async () => {
    expect(await buttonsOf(confirmAction('删除？', '删除'))).toEqual(['取消', '确定'])
    document.body.innerHTML = ''
    expect(await buttonsOf(confirmAction('删除？', '删除', { confirmButtonText: '删除' }))).toEqual(['取消', '删除'])
    document.body.innerHTML = ''
  })
})
