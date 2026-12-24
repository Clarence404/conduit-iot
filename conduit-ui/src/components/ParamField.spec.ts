/** ParamField 组件测试：布尔与枚举选项文字随界面语言变化。 */
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import ParamField from './ParamField.vue'
import { setLocale } from '@/i18n'

const bool = { dataType: 'BOOL' as const, min: null, max: null, decimals: null, enumItems: null, unit: null }

describe('ParamField', () => {
  it('relabels the boolean options after switching to English', async () => {
    const wrapper = mount(ParamField, { props: { modelValue: undefined, def: bool }, global: { plugins: [ElementPlus] } })
    expect(wrapper.text()).toContain('是（true）')

    setLocale('en', { persist: false })
    await wrapper.vm.$nextTick()

    expect(wrapper.text()).toContain('Yes (true)')
    expect(wrapper.text()).toContain('No (false)')
  })
})
