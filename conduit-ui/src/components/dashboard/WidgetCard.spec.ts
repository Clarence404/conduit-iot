/** WidgetCard 组件测试（V0.6-A spec 5.6）：标题与右上角数据时间、加载中骨架、失败显示「加载失败，重试」并发出 retry、提示文字。 */
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import WidgetCard from './WidgetCard.vue'

function mountCard(props: Record<string, unknown>) {
  return mount(WidgetCard, { props, slots: { default: '<div data-test="body">内容</div>' }, global: { plugins: [ElementPlus] } })
}

describe('WidgetCard', () => {
  it('shows title, data time and content', () => {
    const w = mountCard({ title: '功率', time: new Date(2026, 11, 15, 8, 5, 9).getTime() })
    expect(w.find('[data-test="widget-title"]').text()).toBe('功率')
    expect(w.find('[data-test="widget-time"]').text()).toBe('2026-12-15 08:05:09')
    expect(w.find('[data-test="body"]').exists()).toBe(true)
  })

  it('shows a skeleton while loading and no content', () => {
    const w = mountCard({ title: 'x', loading: true })
    expect(w.find('.el-skeleton').exists()).toBe(true)
    expect(w.find('[data-test="body"]').exists()).toBe(false)
  })

  it('shows 加载失败，重试 on error and emits retry', async () => {
    const w = mountCard({ title: 'x', error: true })
    expect(w.text()).toContain('加载失败，重试')
    expect(w.find('[data-test="body"]').exists()).toBe(false)
    await w.find('[data-test="widget-retry"]').trigger('click')
    expect(w.emitted('retry')).toHaveLength(1)
  })

  it('shows a message instead of content', () => {
    const w = mountCard({ title: 'x', message: '无权查看或已删除' })
    expect(w.find('[data-test="widget-message"]').text()).toBe('无权查看或已删除')
    expect(w.find('[data-test="body"]').exists()).toBe(false)
  })
})
