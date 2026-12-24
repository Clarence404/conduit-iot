/** installI18n 的测试：经应用级全局配置，编程式 ElMessageBox 的按钮文字随当前界面语言切换（不在 el-config-provider 之内）。 */
import { afterEach, describe, expect, it } from 'vitest'
import { createApp, defineComponent, h, nextTick } from 'vue'
import ElementPlus, { ElMessageBox } from 'element-plus'
import { flushPromises } from '@vue/test-utils'
import { setLocale } from './index'
import { installI18n } from './install'

/** 最近打开的消息框里的按钮文字（之前关闭的消息框在离场动画期间仍留在 DOM 中） */
function buttonTexts(): string[] {
  const boxes = document.querySelectorAll('.el-message-box')
  const last = boxes[boxes.length - 1]
  return last ? [...last.querySelectorAll('.el-message-box__btns button')].map((b) => b.textContent?.trim() ?? '') : []
}

/** 打开一个确认框（不等待用户操作；关闭时的拒绝被吞掉）并等待渲染 */
async function openConfirm(): Promise<void> {
  void ElMessageBox.confirm('message', 'title').catch(() => undefined)
  await nextTick()
  await flushPromises()
}

describe('installI18n', () => {
  afterEach(async () => {
    ElMessageBox.close()
    await flushPromises()
    document.body.innerHTML = ''
    setLocale('zh-CN', { persist: false })
  })

  it('programmatic message boxes follow the current language in both directions', async () => {
    const app = createApp(defineComponent({ render: () => h('div') }))
    app.use(ElementPlus)
    installI18n(app)
    const root = document.createElement('div')
    document.body.appendChild(root)
    app.mount(root)

    await openConfirm()
    expect(buttonTexts()).toEqual(['取消', '确定'])
    ElMessageBox.close()
    await flushPromises()

    setLocale('en', { persist: false })
    await openConfirm()
    expect(buttonTexts()).toEqual(['Cancel', 'OK'])
    ElMessageBox.close()
    await flushPromises()

    setLocale('zh-CN', { persist: false })
    await openConfirm()
    expect(buttonTexts()).toEqual(['取消', '确定'])
    app.unmount()
  })
})
