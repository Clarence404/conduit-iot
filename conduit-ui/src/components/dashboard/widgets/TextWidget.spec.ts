/** TextWidget 组件测试（V0.6-A spec 5.3）：纯文本按原样显示，HTML 不被渲染（文本插值，不用 v-html）。 */
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import TextWidget from './TextWidget.vue'

describe('TextWidget', () => {
  it('htmlRenderedAsText', () => {
    const w = mount(TextWidget, {
      props: { title: '说明', config: { text: '<b>加粗</b>\n第二行<script>x</script>' } },
      global: { plugins: [ElementPlus] },
    })
    const body = w.find('[data-test="text"]')
    expect(body.text()).toContain('<b>加粗</b>')
    expect(body.find('b').exists()).toBe(false)
    expect(body.find('script').exists()).toBe(false)
    expect(body.element.textContent).toContain('\n第二行')
  })
})
