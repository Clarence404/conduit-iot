/** DashboardGrid 组件测试（V0.6-A spec 5.2、5.6）：24 列 CSS Grid，按组件的 x / y / w / h 摆放（网格行列从 1 起），只渲染不拖动。 */
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import DashboardGrid from './DashboardGrid.vue'
import type { DashboardWidget } from '@/api/dashboards'

const WIDGETS: DashboardWidget[] = [
  { id: 'a', type: 'TEXT', x: 0, y: 0, w: 6, h: 4, config: { text: 'A' } },
  { id: 'b', type: 'TEXT', x: 6, y: 2, w: 18, h: 3, config: { text: 'B' } },
]

describe('DashboardGrid', () => {
  it('places each widget by grid column and row', () => {
    const w = mount(DashboardGrid, {
      props: { widgets: WIDGETS },
      slots: { default: '<template #default="{ widget }"><span class="inner">{{ widget.id }}</span></template>' },
    })
    const cells = w.findAll('[data-test="widget-cell"]')
    expect(cells.map((c) => c.text())).toEqual(['a', 'b'])
    expect(cells[1].attributes('style')).toContain('grid-column: 7 / span 18')
    expect(cells[1].attributes('style')).toContain('grid-row: 3 / span 3')
  })
})
